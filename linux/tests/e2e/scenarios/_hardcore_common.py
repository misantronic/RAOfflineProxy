from __future__ import annotations

from linux.tests.e2e.scenarios._miyoo_common import cfg_value

USER = "testuser"
TOKEN = "tok-testuser-000000000001"
MSLUG_HASH = "b43c8b4ec999588c04dad79bb8bcc745"
MSLUG_GAME_ID = 1447
HARDCORE_KEY = "cheevos_hardcore_mode_enable"
CUSTOM_HOST_KEY = "cheevos_custom_host"
PROXY_TAG = "RAOfflineProxy"


class OnlineHardcoreChecks:
    """Shared by every device suite; the importing module provides the `installed` fixture."""

    def retroarch_value(self, installed, key: str):
        return cfg_value(installed.container.read_file(installed.device.retroarch_cfg), key)

    def start_hardcore_session(self, installed) -> None:
        installed.emulator.boot_sequence(USER, TOKEN, MSLUG_HASH)
        status, payload = installed.emulator.start_session(
            USER, TOKEN, MSLUG_GAME_ID, hardcore=1, rom_hash=MSLUG_HASH
        )
        assert status == 200 and payload["Success"] is True

    def hardcore_award(self, installed, achievement_id: int) -> tuple:
        return installed.emulator.award(
            USER, TOKEN, achievement_id, hardcore=1, rom_hash=MSLUG_HASH
        )

    def test_online_hardcore_goes_out_verbatim(self, installed):
        installed.cli.run("start-proxy", check=True)
        assert self.retroarch_value(installed, HARDCORE_KEY) == "true"
        self.start_hardcore_session(installed)
        installed.ra.clear_journal()

        status, payload = self.hardcore_award(installed, 22001)
        assert status == 200 and payload["Success"] is True

        award = installed.ra.journal("awardachievement")[-1]
        assert award["params"]["h"] == "1"
        assert award["userAgent"] == installed.emulator.user_agent
        assert installed.ra.violations() == []

    def test_connection_lost_mid_game_keeps_the_unlock(self, installed):
        installed.cli.run("start-proxy", check=True)
        self.start_hardcore_session(installed)
        installed.go_offline()
        assert installed.wait_for_online(False), "service never noticed the outage"

        status, _payload = self.hardcore_award(installed, 22002)
        assert status == 503, "the emulator has to keep retrying in hardcore"
        assert installed.cli.pending_award_count() == 1

        installed.go_online()
        assert installed.wait_for_online(True), "service never saw the network return"
        assert installed.wait_for_pending(0), "the casual copy was never flushed"
        assert 22002 in installed.ra.unlocks(USER, MSLUG_GAME_ID)

        status, _payload = self.hardcore_award(installed, 22002)
        assert status == 200
        awards = installed.ra.journal("awardachievement")
        assert [entry["params"]["h"] for entry in awards] == ["0", "1"]
        assert PROXY_TAG in awards[0]["userAgent"]
        assert PROXY_TAG not in awards[1]["userAgent"]
        assert installed.ra.violations() == []

    def test_offline_start_is_casual_until_the_stop(self, installed):
        installed.cli.run("start-proxy", check=True)
        installed.emulator.boot_sequence(USER, TOKEN, MSLUG_HASH)
        installed.cli.run("stop-proxy", check=True)
        installed.ra.clear_journal()

        installed.go_offline()
        installed.cli.run("start-proxy", check=True)
        assert installed.wait_for_online(False)
        assert self.retroarch_value(installed, HARDCORE_KEY) == "false"
        assert self.retroarch_value(installed, CUSTOM_HOST_KEY) == installed.device.proxy_value

        status, payload = installed.emulator.start_session(
            USER, TOKEN, MSLUG_GAME_ID, hardcore=1, rom_hash=MSLUG_HASH
        )
        assert status == 200 and payload["Success"] is True
        status, payload = self.hardcore_award(installed, 22003)
        assert status == 200 and payload["Error"] == "queued_offline"

        installed.go_online()
        assert installed.wait_for_online(True)
        assert installed.wait_for_pending(0)
        award = installed.ra.journal("awardachievement")[-1]
        assert award["params"]["h"] == "0"
        assert PROXY_TAG in award["userAgent"]
        assert installed.ra.violations() == []

        installed.cli.run("stop-proxy", check=True)
        assert self.retroarch_value(installed, HARDCORE_KEY) == "true"
