import json
import unittest
import tempfile
from pathlib import Path
from types import MethodType

from linux.raofflineproxy import proxy_service
from linux.raofflineproxy import cache_keys
from linux.raofflineproxy import image_cache
from linux.raofflineproxy import storage
from linux.raofflineproxy.hardcore_session import SessionOrigins


class LinuxProxyCacheKeyTests(unittest.TestCase):
    def test_storage_upsert_cache_preserves_source_rom_path(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            try:
                cache_key = cache_keys.patch(10701, "misantronic")
                store.upsert_cache(
                    cache_key,
                    '{"Success":true,"PatchData":{"Title":"Tetris"}}',
                    source_rom_path="/gb/tetris.gb",
                )
                store.upsert_cache(
                    cache_key,
                    '{"Success":true,"PatchData":{"Title":"Tetris DX"}}',
                )

                cached = store.get_cache(cache_key)

                self.assertIsNotNone(cached)
                self.assertEqual(cached["sourceRomPath"], "/gb/tetris.gb")
                self.assertIn("Tetris DX", cached["responseBody"])
            finally:
                store.close()

    def test_login2_uses_user_cache_key(self) -> None:
        key = proxy_service.cache_key_for_request(
            "/dorequest.php",
            "r=login2&u=misantronic&p=token",
        )

        self.assertEqual(key, "login2::misantronic")

    def test_login_uses_login2_cache_key(self) -> None:
        key = proxy_service.cache_key_for_request(
            "/dorequest.php",
            "r=login&u=misantronic&p=token",
        )

        self.assertEqual(key, "login2::misantronic")

    def test_patch_uses_patch_cache_key(self) -> None:
        key = proxy_service.cache_key_for_request(
            "/dorequest.php",
            "r=patch&u=misantronic&t=token&g=10701",
        )

        self.assertEqual(key, "patch:10701:misantronic")

    def test_unlocks_uses_softcore_unlocks_cache_key(self) -> None:
        key = proxy_service.cache_key_for_request(
            "/dorequest.php?r=unlocks&g=10701&h=0&u=misantronic&t=token",
            "",
        )

        self.assertEqual(key, "unlocks:10701:misantronic:0")

    def test_achievementsets_prefers_hash_scoped_cache_key(self) -> None:
        key = proxy_service.cache_key_for_request(
            "/dorequest.php",
            "r=achievementsets&u=misantronic&t=token&m=0e5f788550ca1fad8d4e5034d9964307",
        )

        self.assertEqual(
            key,
            "achievementsets:0e5f788550ca1fad8d4e5034d9964307:misantronic",
        )

    def test_achievementsets_cache_key_normalizes_hash_scope(self) -> None:
        key = proxy_service.cache_key_for_request(
            "/dorequest.php",
            "r=achievementsets&u=misantronic&t=token&m=ABCDEF123456",
        )

        self.assertEqual(key, "achievementsets:abcdef123456:misantronic")

    def test_should_cache_action_allows_login2(self) -> None:
        self.assertTrue(proxy_service.should_cache_action("login2", "/dorequest.php"))

    def test_should_cache_action_allows_non_allowlisted_dorequest_actions(self) -> None:
        self.assertTrue(
            proxy_service.should_cache_action("somefutureaction", "/dorequest.php")
        )

    def test_should_cache_action_rejects_startsession(self) -> None:
        self.assertFalse(
            proxy_service.should_cache_action("startsession", "/dorequest.php")
        )

    def test_should_cache_action_rejects_non_dorequest_path(self) -> None:
        self.assertFalse(proxy_service.should_cache_action("badge", "/Badge/12345.png"))

    def test_offline_requests_hit_manual_cache_keys(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            try:
                store.upsert_cache(
                    cache_keys.game_id("ABCDEF"),
                    '{"GameID":10701}',
                )
                store.upsert_cache(
                    cache_keys.patch(10701, "misantronic"),
                    '{"Success":true,"PatchData":{"Title":"Tetris"}}',
                )
                store.upsert_cache(
                    cache_keys.unlocks(10701, "misantronic"),
                    '{"Success":true,"UserUnlocks":[52113]}',
                )
                store.upsert_cache(
                    cache_keys.start_session(10701, "misantronic"),
                    '{"Success":true,"Unlocks":[{"ID":52113,"When":1700000000}]}',
                )
                store.upsert_cache(
                    cache_keys.achievementsets(
                        "0e5f788550ca1fad8d4e5034d9964307", "misantronic"
                    ),
                    '{"Success":true,"GameId":10701,"Achievements":{"52113":{"ID":52113,"Title":"Test"}}}',
                )

                game_id_response = runtime.handle_offline_request(
                    "/dorequest.php?r=gameid&m=abcdef&u=misantronic&t=token",
                    "",
                    "gameid",
                )
                patch_response = runtime.handle_offline_request(
                    "/dorequest.php?r=patch&g=10701&u=misantronic&t=token",
                    "",
                    "patch",
                )
                unlocks_response = runtime.handle_offline_request(
                    "/dorequest.php?r=unlocks&g=10701&h=0&u=misantronic&t=token",
                    "",
                    "unlocks",
                )
                achievementsets_response = runtime.handle_offline_request(
                    "/dorequest.php?r=achievementsets&u=misantronic&t=token&m=0e5f788550ca1fad8d4e5034d9964307",
                    "",
                    "achievementsets",
                )

                self.assertIn(b'"GameID":10701', game_id_response)
                self.assertIn(b'"Title":"Tetris"', patch_response)
                self.assertIn(b'"UserUnlocks":[52113]', unlocks_response)
                self.assertIn(b'"GameId":10701', achievementsets_response)
            finally:
                store.close()

    def test_offline_achievementsets_cache_hit_is_case_insensitive_for_hash(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            try:
                store.upsert_cache(
                    cache_keys.achievementsets("abcdef123456", "misantronic"),
                    '{"Success":true,"GameId":10701,"Title":"Tetris"}',
                )

                achievementsets_response = runtime.handle_offline_request(
                    "/dorequest.php?r=achievementsets&u=misantronic&t=token&m=ABCDEF123456",
                    "",
                    "achievementsets",
                )

                self.assertIn(b'"GameId":10701', achievementsets_response)
                self.assertNotIn(b'"Error":"no cached response"', achievementsets_response)
            finally:
                store.close()

    def test_offline_achievementsets_serves_another_disc_of_the_same_game(self) -> None:
        """MGS3 Disc 3: its gameid is cached, but the achievement sets only under Disc 1's hash."""
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            try:
                store.upsert_cache(cache_keys.game_id("disc3hash"), '{"Success":true,"GameID":2831}')
                store.upsert_cache(
                    cache_keys.achievementsets("disc1hash", "misantronic"),
                    '{"Success":true,"GameId":2831,"Title":"Metal Gear Solid 3"}',
                )
                store.upsert_cache(
                    cache_keys.achievementsets("otherhash", "misantronic"),
                    '{"Success":true,"GameId":10701,"Title":"Tetris"}',
                )

                response = runtime.handle_offline_request(
                    "/dorequest.php?r=achievementsets&u=Misantronic&t=token&m=disc3hash",
                    "",
                    "achievementsets",
                )
                self.assertIn(b'"GameId":2831', response)

                other_user = runtime.handle_offline_request(
                    "/dorequest.php?r=achievementsets&u=someoneelse&t=token&m=disc3hash",
                    "",
                    "achievementsets",
                )
                self.assertIn(b'"Error":"no cached response"', other_user)
            finally:
                store.close()

    def test_offline_startsession_prefers_cached_live_response(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            try:
                store.upsert_cache(
                    cache_keys.start_session(10701, "misantronic"),
                    '{"Success":true,"ServerNow":1700000000,"Unlocks":[{"ID":52113,"When":1700000000}],"HardcoreUnlocks":[]}',
                )

                response = runtime.handle_start_session(
                    "/dorequest.php?r=startsession&u=misantronic&t=token&g=10701&h=0&m=hash&l=12.1",
                    "",
                )

                self.assertIn(b'"ID":52113', response)
            finally:
                store.close()

    def test_offline_startsession_includes_pending_awards(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            try:
                store.upsert_cache(
                    cache_keys.patch(10701, "misantronic"),
                    '{"Success":true,"PatchData":{"Title":"Tetris","Achievements":{"1":{"ID":1,"Title":"First"},"2":{"ID":2,"Title":"Second"}}}}',
                )
                store.upsert_cache(
                    cache_keys.unlocks(10701, "misantronic"),
                    '{"Success":true,"UserUnlocks":[1]}',
                )
                store.upsert_cache(
                    cache_keys.start_session(10701, "misantronic"),
                    '{"Success":true,"ServerNow":1700000000,"Unlocks":[{"ID":1,"When":1700000000}],"HardcoreUnlocks":[]}',
                )
                store.upsert_pending_award(
                    {
                        "achievementId": 2,
                        "queryString": "/dorequest.php?r=awardachievement",
                        "requestBody": "a=2&u=misantronic&h=0",
                        "userAgent": "RetroArch/1.20.0",
                        "queuedAt": 1700000000000,
                        "retryCount": 0,
                        "lastError": None,
                        "status": "pending",
                        "payloadHash": "hash-2",
                        "prevHash": "hash-1",
                        "signature": "sig",
                        "signedAt": 1700000000000,
                    }
                )

                response = runtime.handle_start_session(
                    "/dorequest.php?r=startsession&u=misantronic&t=token&g=10701&h=0&m=hash&l=12.1",
                    "",
                )

                self.assertIn(b'"ID":1', response)
                self.assertIn(b'"ID":2', response)
            finally:
                store.close()

    def test_offline_unlocks_includes_pending_awards(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            try:
                store.upsert_cache(
                    cache_keys.patch(10701, "misantronic"),
                    '{"Success":true,"PatchData":{"Title":"Tetris","Achievements":{"1":{"ID":1,"Title":"First"},"2":{"ID":2,"Title":"Second"}}}}',
                )
                store.upsert_cache(
                    cache_keys.unlocks(10701, "misantronic"),
                    '{"Success":true,"UserUnlocks":[1]}',
                )
                store.upsert_pending_award(
                    {
                        "achievementId": 2,
                        "queryString": "/dorequest.php?r=awardachievement",
                        "requestBody": "a=2&u=misantronic&h=0",
                        "userAgent": "RetroArch/1.20.0",
                        "queuedAt": 1700000000000,
                        "retryCount": 0,
                        "lastError": None,
                        "status": "pending",
                        "payloadHash": "hash-2",
                        "prevHash": "hash-1",
                        "signature": "sig",
                        "signedAt": 1700000000000,
                    }
                )

                response = runtime.handle_offline_request(
                    "/dorequest.php?r=unlocks&g=10701&h=0&u=misantronic&t=token",
                    "",
                    "unlocks",
                )

                self.assertIn(b'"UserUnlocks":[1,2]', response)
            finally:
                store.close()

    def test_offline_hardcore_unlocks_returns_softcore_cached_response(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.activity = proxy_service.GameActivityTracker()
            runtime.config_data = {}
            try:
                store.upsert_cache(
                    cache_keys.patch(10701, "misantronic"),
                    '{"Success":true,"PatchData":{"Title":"Tetris","Achievements":{"1":{"ID":1,"Title":"First"}}}}',
                )
                store.upsert_cache(
                    cache_keys.unlocks(10701, "misantronic"),
                    '{"Success":true,"UserUnlocks":[1]}',
                )

                def is_online(_self) -> bool:
                    return False

                runtime.is_online = MethodType(is_online, runtime)

                response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    "r=unlocks&g=10701&h=1&u=misantronic&t=token",
                    {},
                )

                self.assertIn(b'"UserUnlocks":[1]', response)
                self.assertNotIn(b'"Error":"upstream unavailable"', response)
            finally:
                store.close()

    def test_queue_offline_award_returns_requested_achievement_id(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            try:
                store.upsert_cache(
                    cache_keys.login("misantronic"),
                    '{"Success":true,"Score":1234}',
                )

                response = runtime.queue_offline_award(
                    "/dorequest.php?r=awardachievement&a=52114&u=misantronic&t=token&h=0",
                    "a=52114&u=misantronic&t=token&h=0&v=testhash",
                    {"User-Agent": "RetroArch/1.20.0"},
                )

                _, _, raw_body = response.partition(b"\r\n\r\n")
                payload = json.loads(raw_body.decode("utf-8"))

                self.assertTrue(payload["Success"])
                self.assertEqual(payload["Score"], 1234)
                self.assertEqual(payload["AchievementID"], 52114)
                self.assertEqual(payload["Error"], "queued_offline")
            finally:
                store.close()

    def test_online_softcore_award_schedules_background_refresh(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            original_schedule = proxy_service.ProxyRuntimeServer.schedule_post_award_refresh
            try:
                def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                    self.assertEqual(method, "POST")
                    self.assertIn("r=awardachievement", raw_body)
                    return (
                        "success",
                        200,
                        "OK",
                        b'{"Success":true,"AchievementID":52114}',
                        "application/json",
                        '{"Success":true,"AchievementID":52114}',
                    )
                scheduled = {}

                def fake_schedule(_self, path, raw_body, headers):
                    scheduled["call"] = (path, raw_body, headers)

                runtime.forward_to_upstream_result = MethodType(
                    forward_to_upstream_result, runtime
                )
                proxy_service.ProxyRuntimeServer.schedule_post_award_refresh = (
                    fake_schedule
                )

                response = runtime.handle_award_request(
                    "/dorequest.php?r=awardachievement&a=52114&g=10701&u=misantronic&t=token&h=0",
                    "r=awardachievement&a=52114&g=10701&u=misantronic&t=token&h=0",
                    {"User-Agent": "RetroArch/1.20.0"},
                )

                self.assertIn(b'"AchievementID":52114', response)
                self.assertEqual(
                    scheduled["call"],
                    (
                        "/dorequest.php?r=awardachievement&a=52114&g=10701&u=misantronic&t=token&h=0",
                        "r=awardachievement&a=52114&g=10701&u=misantronic&t=token&h=0",
                        {"User-Agent": "RetroArch/1.20.0"},
                    ),
                )
            finally:
                proxy_service.ProxyRuntimeServer.schedule_post_award_refresh = (
                    original_schedule
                )
                store.close()

    def test_refresh_caches_after_online_award_updates_unlocks_and_startsession(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            original_cache_unlocks = proxy_service.cache_unlocks
            original_cache_session = proxy_service.cache_session
            try:
                refreshed = {}

                def fake_cache_unlocks(
                    game_id, credentials, user_agent, config_data, storage
                ):
                    refreshed["unlocks"] = (
                        game_id,
                        credentials,
                        user_agent,
                        config_data,
                        storage,
                    )
                    storage.upsert_cache(
                        cache_keys.unlocks(game_id, credentials["user"]),
                        '{"Success":true,"UserUnlocks":[52114]}',
                    )

                def fake_cache_session(game_id, credentials, storage):
                    refreshed["startsession"] = (game_id, credentials, storage)
                    storage.upsert_cache(
                        cache_keys.start_session(game_id, credentials["user"]),
                        '{"Success":true,"Unlocks":[{"ID":52114,"When":1700000000}],"HardcoreUnlocks":[],"ServerNow":1700000000}',
                    )

                proxy_service.cache_unlocks = fake_cache_unlocks
                proxy_service.cache_session = fake_cache_session

                runtime.refresh_caches_after_online_award(
                    "/dorequest.php?r=awardachievement&a=52114&g=10701&u=misantronic&t=token&h=0",
                    "r=awardachievement&a=52114&g=10701&u=misantronic&t=token&h=0",
                    {"User-Agent": "RetroArch/1.20.0"},
                )

                self.assertEqual(
                    refreshed["unlocks"][0:3],
                    (
                        10701,
                        {"user": "misantronic", "token": "token"},
                        "RetroArch/1.20.0",
                    ),
                )
                self.assertEqual(
                    refreshed["startsession"][0:2],
                    (10701, {"user": "misantronic", "token": "token"}),
                )
                self.assertEqual(
                    store.get_cache(cache_keys.unlocks(10701, "misantronic"))["responseBody"],
                    '{"Success":true,"UserUnlocks":[52114]}',
                )
                self.assertIn(
                    '"ID":52114',
                    store.get_cache(cache_keys.start_session(10701, "misantronic"))["responseBody"],
                )
            finally:
                proxy_service.cache_unlocks = original_cache_unlocks
                proxy_service.cache_session = original_cache_session
                store.close()

    def test_refresh_caches_after_online_award_resolves_game_from_cached_patch(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            original_cache_unlocks = proxy_service.cache_unlocks
            original_cache_session = proxy_service.cache_session
            try:
                store.upsert_cache(
                    cache_keys.patch(10701, "misantronic"),
                    '{"Success":true,"PatchData":{"Achievements":[{"ID":52114,"Title":"Test"}]}}',
                )
                refreshed = {}

                def fake_cache_unlocks(
                    game_id, credentials, user_agent, config_data, storage
                ):
                    refreshed["unlocks"] = game_id

                def fake_cache_session(game_id, credentials, storage):
                    refreshed["startsession"] = game_id

                proxy_service.cache_unlocks = fake_cache_unlocks
                proxy_service.cache_session = fake_cache_session

                runtime.refresh_caches_after_online_award(
                    "/dorequest.php?r=awardachievement&a=52114&u=misantronic&t=token&h=0",
                    "r=awardachievement&a=52114&u=misantronic&t=token&h=0",
                    {"User-Agent": "RetroArch/1.20.0"},
                )

                self.assertEqual(refreshed, {"unlocks": 10701, "startsession": 10701})
            finally:
                proxy_service.cache_unlocks = original_cache_unlocks
                proxy_service.cache_session = original_cache_session
                store.close()

    def test_online_startsession_is_cached_even_though_general_policy_excludes_it(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            try:

                def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                    self.assertEqual(method, "POST")
                    self.assertIn("r=startsession", raw_body)
                    return (
                        "success",
                        200,
                        "OK",
                        b'{"Success":true,"ServerNow":1700000000,"Unlocks":[{"ID":52113,"When":1700000000}],"HardcoreUnlocks":[]}',
                        "application/json",
                        '{"Success":true,"ServerNow":1700000000,"Unlocks":[{"ID":52113,"When":1700000000}],"HardcoreUnlocks":[]}',
                    )

                runtime.forward_to_upstream_result = MethodType(
                    forward_to_upstream_result, runtime
                )

                response = runtime.handle_online_request(
                    "POST",
                    "/dorequest.php",
                    "r=startsession&u=misantronic&t=token&g=10701&h=0&m=hash&l=12.1",
                    "startsession",
                    {},
                )

                self.assertIn(b'"ID":52113', response)
                cached = store.get_cache(cache_keys.start_session(10701, "misantronic"))
                self.assertIsNotNone(cached)
                self.assertIn('"ID":52113', cached["responseBody"])
                unlocks = store.get_cache(cache_keys.unlocks(10701, "misantronic"))
                self.assertIsNotNone(unlocks)
                self.assertEqual(
                    unlocks["responseBody"],
                    '{"Success":true,"UserUnlocks":[52113]}',
                )
            finally:
                store.close()

    def test_online_startsession_replaces_stale_unlock_cache(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            try:
                store.upsert_cache(
                    cache_keys.unlocks(10701, "misantronic"),
                    '{"Success":true,"UserUnlocks":[1,2,3,4,5,6,7]}',
                )

                def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                    self.assertEqual(method, "POST")
                    self.assertIn("r=startsession", raw_body)
                    return (
                        "success",
                        200,
                        "OK",
                        b'{"Success":true,"ServerNow":1700000000,"Unlocks":[{"ID":1,"When":1700000000},{"ID":2,"When":1700000000},{"ID":3,"When":1700000000},{"ID":4,"When":1700000000}],"HardcoreUnlocks":[]}',
                        "application/json",
                        '{"Success":true,"ServerNow":1700000000,"Unlocks":[{"ID":1,"When":1700000000},{"ID":2,"When":1700000000},{"ID":3,"When":1700000000},{"ID":4,"When":1700000000}],"HardcoreUnlocks":[]}',
                    )

                runtime.forward_to_upstream_result = MethodType(
                    forward_to_upstream_result, runtime
                )

                runtime.handle_online_request(
                    "POST",
                    "/dorequest.php",
                    "r=startsession&u=misantronic&t=token&g=10701&h=0&m=hash&l=12.1",
                    "startsession",
                    {},
                )

                unlocks = store.get_cache(cache_keys.unlocks(10701, "misantronic"))
                self.assertIsNotNone(unlocks)
                self.assertEqual(
                    unlocks["responseBody"],
                    '{"Success":true,"UserUnlocks":[1,2,3,4]}',
                )
            finally:
                store.close()

    def test_static_badge_request_serves_cached_asset(self) -> None:
        badge_path = image_cache.STATIC_DIR / "Badge" / "test.png"
        badge_path.parent.mkdir(parents=True, exist_ok=True)
        badge_path.write_bytes(b"png")
        runtime = object.__new__(proxy_service.ProxyRuntimeServer)
        runtime.session_origins = SessionOrigins()
        try:
            response = runtime.process_proxy_request(
                "GET",
                "/Badge/test.png",
                "",
                {},
            )

            self.assertIn(b"HTTP/1.1 200 OK", response)
            self.assertTrue(response.endswith(b"png"))
        finally:
            if badge_path.exists():
                badge_path.unlink()
            badge_dir = badge_path.parent
            if badge_dir.exists() and not any(badge_dir.iterdir()):
                badge_dir.rmdir()

    def test_login2_tries_upstream_even_when_offline_probe_fails(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            runtime.has_internet = False

            def is_online(_self) -> bool:
                return False

            def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                self.assertEqual(method, "POST")
                self.assertIn("r=login2", raw_body)
                return (
                    "success",
                    200,
                    "OK",
                    b'{"Success":true,"User":"misantronic","Token":"abc"}',
                    "application/json",
                    '{"Success":true,"User":"misantronic","Token":"abc"}',
                )

            runtime.is_online = MethodType(is_online, runtime)
            runtime.forward_to_upstream_result = MethodType(
                forward_to_upstream_result, runtime
            )

            try:
                response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    "r=login2&u=misantronic&p=token",
                    {},
                )

                self.assertIn(b'"Success":true', response)
                cached = store.get_cache(cache_keys.login("misantronic"))
                self.assertIsNotNone(cached)
                self.assertIn('"Token":"abc"', cached["responseBody"])
            finally:
                store.close()

    def test_login_tries_upstream_and_caches_as_login2_when_offline_probe_fails(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            runtime.has_internet = False

            def is_online(_self) -> bool:
                return False

            def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                self.assertEqual(method, "POST")
                self.assertIn("r=login", raw_body)
                return (
                    "success",
                    200,
                    "OK",
                    b'{"Success":true,"User":"misantronic","Token":"abc"}',
                    "application/json",
                    '{"Success":true,"User":"misantronic","Token":"abc"}',
                )

            runtime.is_online = MethodType(is_online, runtime)
            runtime.forward_to_upstream_result = MethodType(
                forward_to_upstream_result, runtime
            )

            try:
                response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    "r=login&u=misantronic&p=token",
                    {},
                )

                self.assertIn(b'"Success":true', response)
                cached = store.get_cache(cache_keys.login("misantronic"))
                self.assertIsNotNone(cached)
                self.assertIn('"Token":"abc"', cached["responseBody"])
            finally:
                store.close()

    def test_offline_login_returns_cached_login2_response(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            runtime.has_internet = False
            try:
                store.upsert_cache(
                    cache_keys.login("misantronic"),
                    '{"Success":true,"User":"misantronic","Token":"abc"}',
                )

                def is_online(_self) -> bool:
                    return False

                def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                    return (
                        "network_error",
                        503,
                        "Service Unavailable",
                        b'{"Success":false,"Error":"offline"}',
                        "application/json",
                        '{"Success":false,"Error":"offline"}',
                    )

                runtime.is_online = MethodType(is_online, runtime)
                runtime.forward_to_upstream_result = MethodType(
                    forward_to_upstream_result, runtime
                )

                response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    "r=login&u=misantronic&p=token",
                    {},
                )

                self.assertIn(b'"Success":true', response)
                self.assertIn(b'"Token":"abc"', response)
            finally:
                store.close()

    def test_cacheable_request_falls_back_to_offline_cache_on_network_error(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            runtime.has_internet = True
            try:
                store.upsert_cache(
                    cache_keys.game_id("46599031EF71117C587BD3666C326C07"),
                    '{"GameID":2593}',
                )

                def is_online(_self) -> bool:
                    return True

                def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                    self.assertEqual(method, "POST")
                    self.assertIn("r=gameid", raw_body)
                    return (
                        "network_error",
                        503,
                        "Service Unavailable",
                        b'{"Success":false,"Error":"dns"}',
                        "application/json",
                        '{"Success":false,"Error":"dns"}',
                    )

                runtime.is_online = MethodType(is_online, runtime)
                runtime.forward_to_upstream_result = MethodType(
                    forward_to_upstream_result, runtime
                )

                response = runtime.handle_online_request(
                    "POST",
                    "/dorequest.php",
                    "r=gameid&m=46599031ef71117c587bd3666c326c07&u=misantronic&t=token",
                    "gameid",
                    {},
                )

                self.assertIn(b'"GameID":2593', response)
                self.assertNotIn(b'"Error":"upstream unavailable"', response)
            finally:
                store.close()

    def test_cached_offline_launch_sequence_survives_stale_online_startup(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.activity = proxy_service.GameActivityTracker()
            runtime.config_data = {}
            runtime.has_internet = True
            try:
                hash_value = "46599031ef71117c587bd3666c326c07"
                game_id = 2593
                user = "misantronic"

                store.upsert_cache(
                    cache_keys.login(user),
                    '{"Success":true,"User":"misantronic","Token":"abc"}',
                )
                store.upsert_cache(
                    cache_keys.game_id(hash_value),
                    '{"GameID":2593}',
                )
                store.upsert_cache(
                    cache_keys.achievementsets(hash_value.upper(), user),
                    '{"Success":true,"GameId":2593,"Title":"Advance Wars 2","Achievements":{"1":{"ID":1,"Title":"First"}}}',
                )
                store.upsert_cache(
                    cache_keys.patch(game_id, user),
                    '{"Success":true,"PatchData":{"Title":"Advance Wars 2","Achievements":{"1":{"ID":1,"Title":"First"}}}}',
                )
                store.upsert_cache(
                    cache_keys.unlocks(game_id, user),
                    '{"Success":true,"UserUnlocks":[1]}',
                )
                store.upsert_cache(
                    cache_keys.start_session(game_id, user),
                    '{"Success":true,"ServerNow":1700000000,"Unlocks":[{"ID":1,"When":1700000000}],"HardcoreUnlocks":[]}',
                )

                online_checks = {"count": 0}
                upstream_calls = []

                def is_online(_self) -> bool:
                    online_checks["count"] += 1
                    return online_checks["count"] == 1

                def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                    action = proxy_service.extract_action(path, raw_body)
                    upstream_calls.append(action)
                    self.assertEqual(method, "POST")
                    if action in {"login", "gameid"}:
                        return (
                            "network_error",
                            503,
                            "Service Unavailable",
                            b'{"Success":false,"Error":"dns"}',
                            "application/json",
                            '{"Success":false,"Error":"dns"}',
                        )
                    self.fail(f"Unexpected upstream call for action={action}")

                runtime.is_online = MethodType(is_online, runtime)
                runtime.forward_to_upstream_result = MethodType(
                    forward_to_upstream_result, runtime
                )

                login_response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    "r=login&u=misantronic&p=token",
                    {},
                )
                gameid_response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    f"r=gameid&m={hash_value}&u={user}&t=abc",
                    {},
                )
                achievementsets_response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    f"r=achievementsets&m={hash_value.upper()}&u={user}&t=abc",
                    {},
                )
                patch_response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    f"r=patch&g={game_id}&u={user}&t=abc",
                    {},
                )
                unlocks_response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    f"r=unlocks&g={game_id}&h=0&u={user}&t=abc",
                    {},
                )
                hardcore_unlocks_response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    f"r=unlocks&g={game_id}&h=1&u={user}&t=abc",
                    {},
                )
                startsession_response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    f"r=startsession&u={user}&t=abc&g={game_id}&h=0&m={hash_value}&l=12.1",
                    {},
                )

                self.assertEqual(upstream_calls, ["login", "gameid"])
                self.assertIn(b'"Token":"abc"', login_response)
                self.assertIn(b'"GameID":2593', gameid_response)
                self.assertIn(b'"GameId":2593', achievementsets_response)
                self.assertIn(b'"Title":"Advance Wars 2"', patch_response)
                self.assertIn(b'"UserUnlocks":[1]', unlocks_response)
                self.assertIn(b'"UserUnlocks":[1]', hardcore_unlocks_response)
                self.assertIn(b'"ID":1', startsession_response)
                self.assertNotIn(b'"Error":"upstream unavailable"', gameid_response)
                self.assertNotIn(b'"Error":"upstream unavailable"', hardcore_unlocks_response)
            finally:
                store.close()

    def test_refresh_unlocks_from_start_session_filters_warning_achievement(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            try:
                runtime.refresh_unlocks_from_start_session(
                    42,
                    "player",
                    '{"Success":true,"Unlocks":[{"ID":1,"When":1},{"ID":101000001,"When":2},{"ID":2,"When":3}]}'
                )

                cached = store.get_cache(cache_keys.unlocks(42, "player"))
                self.assertIsNotNone(cached)
                self.assertEqual(
                    cached["responseBody"],
                    '{"Success":true,"UserUnlocks":[1,2]}'
                )
            finally:
                store.close()

    def test_offline_login2_returns_cached_login2_response(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = storage.Storage(database_path=Path(temp_dir) / "test.sqlite3")
            runtime = object.__new__(proxy_service.ProxyRuntimeServer)
            runtime.session_origins = SessionOrigins()
            runtime.storage = store
            runtime.config_data = {}
            runtime.has_internet = False
            try:
                store.upsert_cache(
                    cache_keys.login("misantronic"),
                    '{"Success":true,"User":"misantronic","Token":"abc"}',
                )

                def is_online(_self) -> bool:
                    return False

                def forward_to_upstream_result(_self, method, path, raw_body, headers, verbatim=True):
                    return (
                        "network_error",
                        503,
                        "Service Unavailable",
                        b'{"Success":false,"Error":"offline"}',
                        "application/json",
                        '{"Success":false,"Error":"offline"}',
                    )

                runtime.is_online = MethodType(is_online, runtime)
                runtime.forward_to_upstream_result = MethodType(
                    forward_to_upstream_result, runtime
                )

                response = runtime.process_proxy_request(
                    "POST",
                    "/dorequest.php",
                    "r=login2&u=misantronic&p=token",
                    {},
                )

                self.assertIn(b'"Success":true', response)
                self.assertIn(b'"Token":"abc"', response)
            finally:
                store.close()

    def test_offline_postactivity_returns_fake_success(self) -> None:
        runtime = object.__new__(proxy_service.ProxyRuntimeServer)
        runtime.session_origins = SessionOrigins()

        def is_online(_self) -> bool:
            return False

        runtime.is_online = MethodType(is_online, runtime)

        response = runtime.process_proxy_request(
            "POST",
            "/dorequest.php",
            "r=postactivity&u=misantronic&t=token&a=3&m=10701&l=10.7",
            {},
        )

        self.assertIn(b"HTTP/1.1 200 OK", response)
        self.assertTrue(response.endswith(b'{"Success":true}'))


if __name__ == "__main__":
    unittest.main()
