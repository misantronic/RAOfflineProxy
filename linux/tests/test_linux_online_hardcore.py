import json
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

from linux.raofflineproxy import (
    cache_keys,
    casual_start,
    main,
    network,
    proxy_service,
    state,
    storage,
)
from linux.raofflineproxy.config import FORCE_CASUAL_KEY, is_casual_forced
from linux.raofflineproxy.flusher import compute_validation_hash
from linux.raofflineproxy.hardcore_session import (
    SessionOrigins,
    casual_request,
    request_game_hash,
    with_hardcore_unlocks,
)

PATH = "/dorequest.php"
USER = "player"
GAME_ID = 77
GAME_HASH = "abc123"
UA = "RetroArch/1.21.0 (Linux)"
HEADERS = {"User-Agent": UA}
START_HARDCORE = f"r=startsession&u={USER}&t=tok&g={GAME_ID}&h=1&m={GAME_HASH}"
AWARD_HARDCORE = f"r=awardachievement&u={USER}&t=tok&a=42&h=1&m={GAME_HASH}&v=old"
LEADERBOARD = f"r=submitlbentry&u={USER}&t=tok&i=9&s=100&m={GAME_HASH}&v=old"


class SessionOriginsTests(unittest.TestCase):
    def test_unknown_session_is_not_live(self) -> None:
        self.assertFalse(SessionOrigins().is_live("abc"))
        self.assertFalse(SessionOrigins().is_live(None))

    def test_keeps_each_game_apart(self) -> None:
        origins = SessionOrigins()
        origins.record("online", live=True)
        origins.record("offline", live=False)
        self.assertTrue(origins.is_live("ONLINE"))
        self.assertFalse(origins.is_live("offline"))

    def test_unknown_hash_follows_the_latest_session(self) -> None:
        origins = SessionOrigins()
        origins.record("disc1", live=True)
        self.assertTrue(origins.is_live("disc2"))
        origins.record("disc1", live=False)
        self.assertFalse(origins.is_live("disc2"))


class CasualRequestTests(unittest.TestCase):
    def test_switches_the_mode_and_the_validation_hash(self) -> None:
        path, body = casual_request(PATH, "r=awardachievement&u=player&t=tok&a=42&h=1&v=old")
        expected = compute_validation_hash(42, "player", 0, 0)
        self.assertEqual(path, PATH)
        self.assertEqual(body, f"r=awardachievement&u=player&t=tok&a=42&h=0&v={expected}")

    def test_keeps_the_unlock_offset(self) -> None:
        _, body = casual_request(PATH, "r=awardachievement&u=player&a=42&h=1&o=90&v=old")
        self.assertIn("o=90", body)
        self.assertTrue(body.endswith(compute_validation_hash(42, "player", 0, 90)))

    def test_rewrites_query_parameters(self) -> None:
        path, body = casual_request(f"{PATH}?r=ping&u=player&h=1&x=abc", "")
        self.assertEqual((path, body), (f"{PATH}?r=ping&u=player&h=0&x=abc", ""))

    def test_reads_the_hash_field_of_each_action(self) -> None:
        self.assertEqual(request_game_hash(PATH, "r=startsession&g=1&m=abc"), "abc")
        self.assertEqual(request_game_hash(PATH, "r=ping&g=1&m=Playing&x=abc"), "abc")
        self.assertIsNone(request_game_hash(PATH, "r=postactivity&a=3&m=1"))

    def test_offline_session_marks_every_unlock_as_done(self) -> None:
        session = json.loads(with_hardcore_unlocks('{"Unlocks":[{"ID":7}],"HardcoreUnlocks":[]}'))
        self.assertEqual(session["HardcoreUnlocks"], [{"ID": 7}])
        self.assertEqual(session["Unlocks"], [{"ID": 7}])


class ForwardHeaderTests(unittest.TestCase):
    def test_live_requests_keep_the_emulator_user_agent(self) -> None:
        self.assertEqual(network.build_forward_headers(HEADERS)["User-Agent"], UA)

    def test_changed_requests_carry_the_proxy_tag(self) -> None:
        tagged = network.build_forward_headers(HEADERS, verbatim=False)["User-Agent"]
        self.assertTrue(tagged.startswith(UA))
        self.assertIn("RAOfflineProxy", tagged)


class ProxyRoutingTests(unittest.TestCase):
    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.store = storage.Storage(database_path=Path(folder.name) / "test.sqlite3")
        self.addCleanup(self.store.close)
        self.server = object.__new__(proxy_service.ProxyRuntimeServer)
        self.server.storage = self.store
        self.server.config_data = {}
        self.server.activity = proxy_service.GameActivityTracker()
        self.server.session_origins = SessionOrigins()
        self.server.pending_award_lock = threading.Lock()
        self.server.schedule_post_award_refresh = lambda *_: None
        self.server.is_online = lambda: self.online
        self.server.forward_to_upstream_result = self.forward
        self.online = True
        self.reachable = True
        self.answer = '{"Success":true}'
        self.sent: list[tuple[str, bool]] = []

    def forward(self, method, path, body, headers, verbatim=True):
        self.sent.append((body, verbatim))
        if not self.reachable:
            return ("network_error", 503, "Service Unavailable", b"", None, None)
        return ("success", 200, "OK", self.answer.encode(), "application/json", self.answer)

    def request(self, body: str) -> bytes:
        return self.server.process_proxy_request("POST", PATH, body, HEADERS)

    def pending(self) -> list[dict]:
        return self.store.get_pending_awards()

    def test_live_hardcore_award_goes_out_verbatim(self) -> None:
        self.request(START_HARDCORE)
        response = self.request(AWARD_HARDCORE)
        self.assertIn(b"200 OK", response)
        self.assertEqual(self.sent, [(START_HARDCORE, True), (AWARD_HARDCORE, True)])
        self.assertEqual(self.pending(), [])

    def test_connection_lost_keeps_the_retry_and_a_casual_copy(self) -> None:
        self.request(START_HARDCORE)
        for online, reachable in ((True, False), (False, False)):
            self.online, self.reachable = online, reachable
            self.assertIn(b"HTTP/1.1 503", self.request(AWARD_HARDCORE))
        (award,) = self.pending()
        self.assertIn("h=0", award["requestBody"])
        self.assertIn(compute_validation_hash(42, USER, 0, 0), award["requestBody"])

    def test_session_started_offline_records_casual(self) -> None:
        self.online = False
        self.assertIn(b"200 OK", self.request(START_HARDCORE))
        self.assertIn(b'"Success":true', self.request(AWARD_HARDCORE))
        self.assertIn("h=0", self.pending()[0]["requestBody"])

        self.online = True
        self.request(AWARD_HARDCORE.replace("a=42", "a=43"))
        body, verbatim = self.sent[-1]
        self.assertIn("h=0", body)
        self.assertFalse(verbatim)

    def test_session_start_falls_back_when_the_connection_drops(self) -> None:
        self.store.upsert_cache(cache_keys.unlocks(GAME_ID, USER), '{"Success":true,"UserUnlocks":[7]}')
        self.reachable = False
        response = self.request(START_HARDCORE)
        self.assertIn(b"200 OK", response)
        session = json.loads(response.split(b"\r\n\r\n", 1)[1])
        self.assertEqual([entry["ID"] for entry in session["HardcoreUnlocks"]], [7])
        self.assertFalse(self.server.session_origins.is_live(GAME_HASH))

    def test_rejected_session_start_is_not_live(self) -> None:
        self.answer = '{"Success":false,"Error":"nope"}'
        self.request(START_HARDCORE)
        self.assertFalse(self.server.session_origins.is_live(GAME_HASH))

    def test_ping_of_an_offline_session_is_sent_as_casual(self) -> None:
        ping = f"r=ping&u={USER}&t=tok&g={GAME_ID}&h=1&x={GAME_HASH}"
        self.request(ping)
        self.assertEqual(self.sent, [(ping.replace("h=1", "h=0"), False)])
        self.request(START_HARDCORE)
        self.request(ping)
        self.assertEqual(self.sent[-1], (ping, True))

    def test_leaderboards_are_never_queued(self) -> None:
        self.online = False
        self.assertIn(b"HTTP/1.1 403", self.request(LEADERBOARD))
        self.online = True
        self.request(START_HARDCORE)
        self.assertIn(b"200 OK", self.request(LEADERBOARD))
        self.assertEqual(self.sent[-1], (LEADERBOARD, True))
        self.online = False
        self.assertIn(b"HTTP/1.1 503", self.request(LEADERBOARD))
        self.assertEqual(self.pending(), [])

    def test_hardcore_unlocks_do_not_replace_the_casual_cache(self) -> None:
        cached = '{"Success":true,"UserUnlocks":[1,2]}'
        self.store.upsert_cache(cache_keys.unlocks(GAME_ID, USER), cached)
        self.answer = '{"Success":true,"UserUnlocks":[1]}'
        self.request(f"r=unlocks&u={USER}&t=tok&g={GAME_ID}&h=1")
        self.assertEqual(self.store.get_cache(cache_keys.unlocks(GAME_ID, USER))["responseBody"], cached)

    def test_session_start_caches_hardcore_unlocks_for_offline_play(self) -> None:
        self.answer = '{"Success":true,"Unlocks":[{"ID":1}],"HardcoreUnlocks":[{"ID":1},{"ID":2}]}'
        self.request(START_HARDCORE)
        cached = json.loads(self.store.get_cache(cache_keys.unlocks(GAME_ID, USER))["responseBody"])
        self.assertEqual(cached["UserUnlocks"], [1, 2])


class CasualDecisionTests(unittest.TestCase):
    def test_follows_the_connection(self) -> None:
        for reachable in (True, False):
            with mock.patch.object(casual_start, "probe_retroachievements", return_value=reachable):
                decided = casual_start.with_casual_decision({"proxy_port": 1234})
            self.assertEqual(is_casual_forced(decided), not reachable)
            self.assertEqual(decided["proxy_port"], 1234)

    def test_a_slow_connection_counts_as_offline(self) -> None:
        release = threading.Event()
        self.addCleanup(release.set)
        with (
            mock.patch.object(casual_start, "START_PROBE_TIMEOUT_SECONDS", 0.05),
            mock.patch.object(casual_start, "probe_retroachievements", side_effect=lambda *_a, **_k: release.wait(5)),
        ):
            self.assertTrue(is_casual_forced(casual_start.with_casual_decision({})))

    def test_undecided_config_stays_casual(self) -> None:
        self.assertTrue(is_casual_forced({}))


class StartCycleTests(unittest.TestCase):
    """Starts through the real entry point, against every config it patches."""

    FILES = {
        "retroarch_cfg": 'cheevos_custom_host = ""\ncheevos_enable = "true"\ncheevos_token = "t"\ncheevos_hardcore_mode_enable = "true"\n',
        "batocera_conf": "global.retroachievements=1\nglobal.retroachievements.hardcore=1\n",
        "ppsspp_ini": "[Achievements]\nAchievementsHost = \nAchievementsChallengeMode = True\n",
        "dolphin_ini": "[Achievements]\nHardcoreEnabled = True\n",
        "pcsx2_ini": "[Achievements]\nChallengeMode = true\n",
        "duckstation_ini": "[Cheevos]\nChallengeMode = true\n",
        "flycast_cfg": "[achievements]\nHardcoreMode = yes\n",
    }

    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        root = Path(folder.name)
        self.paths = {name: root / name for name in self.FILES}
        for name, content in self.FILES.items():
            self.paths[name].write_text(content, encoding="utf-8")
        self.config = {name: str(path) for name, path in self.paths.items()}
        for target, name, value in (
            (state, "STATE_FILE", root / "state.json"),
            (main, "remove_stale_hook", lambda: None),
        ):
            patcher = mock.patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def start(self, online: bool) -> None:
        decided = {**self.config, FORCE_CASUAL_KEY: not online}
        with mock.patch.object(main, "with_casual_decision", return_value=decided):
            main._patch_emulator_configs(self.config, self.config["retroarch_cfg"])

    def stop(self) -> None:
        main._revert_proxy_config(self.config, self.config["retroarch_cfg"])

    def hardcore(self) -> dict[str, bool]:
        text = {name: path.read_text(encoding="utf-8") for name, path in self.paths.items()}
        return {
            "retroarch_cfg": 'mode_enable = "true"' in text["retroarch_cfg"],
            "batocera_conf": "retroachievements.hardcore=1" in text["batocera_conf"],
            "ppsspp_ini": "ChallengeMode = True" in text["ppsspp_ini"],
            "dolphin_ini": "HardcoreEnabled = True" in text["dolphin_ini"],
            "pcsx2_ini": "ChallengeMode = true" in text["pcsx2_ini"],
            "duckstation_ini": "ChallengeMode = true" in text["duckstation_ini"],
            "flycast_cfg": "HardcoreMode = yes" in text["flycast_cfg"],
        }

    def assert_hardcore(self, expected: bool) -> None:
        self.assertEqual(self.hardcore(), dict.fromkeys(self.FILES, expected))

    def assert_patched(self) -> None:
        for name, path in self.paths.items():
            self.assertIn("127.0.0.1:8080", path.read_text(encoding="utf-8"), name)

    def test_online_start_leaves_hardcore_on(self) -> None:
        self.start(online=True)
        self.assert_patched()
        self.assert_hardcore(True)
        self.stop()
        self.assert_hardcore(True)

    def test_offline_start_is_casual_until_the_stop(self) -> None:
        self.start(online=False)
        self.assert_patched()
        self.assert_hardcore(False)
        self.stop()
        self.assert_hardcore(True)

    def test_online_start_after_a_reboot_gives_hardcore_back(self) -> None:
        self.start(online=False)
        self.start(online=False)
        self.start(online=True)
        self.assert_patched()
        self.assert_hardcore(True)
        self.stop()
        self.assert_hardcore(True)

    def test_offline_start_after_a_reboot_still_restores_on_stop(self) -> None:
        self.start(online=True)
        self.start(online=False)
        self.assert_hardcore(False)
        self.stop()
        self.assert_hardcore(True)

    def test_hardcore_off_stays_off(self) -> None:
        for name, content in self.FILES.items():
            off = content.replace("True", "False").replace("Mode = true", "Mode = false")
            off = off.replace("Mode = yes", "Mode = no").replace("hardcore=1", "hardcore=0")
            off = off.replace('mode_enable = "true"', 'mode_enable = "false"')
            self.paths[name].write_text(off, encoding="utf-8")
        for online in (True, False, True):
            self.start(online)
            self.assert_hardcore(False)
        self.stop()
        self.assert_hardcore(False)


if __name__ == "__main__":
    unittest.main()
