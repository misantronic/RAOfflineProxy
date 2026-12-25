from __future__ import annotations

import json

import pytest

from linux.tests.e2e.scenarios._miyoo_common import MiyooLifecycle
from linux.tests.e2e.scenarios._hardcore_common import OnlineHardcoreChecks
from linux.tests.e2e.scenarios._usage_stats_common import UsageStatsChecks

SPRUCE_VERSION_FILE = "/mnt/SDCARD/spruce/spruce"
RA_CONFIG_DIR = "/mnt/SDCARD/Saves/ra-configs"
LEGACY_CFG = "/mnt/SDCARD/RetroArch/.retroarch/retroarch.cfg"


@pytest.fixture
def installed(spruce):
    spruce.install()
    spruce.rom = spruce.stage_rom("mslug.7z")
    return spruce


class TestSpruceLifecycle(MiyooLifecycle):
    def test_zip_unpacks_onto_the_card(self, installed):
        base = installed.device.base_dir
        for entry in ("common.sh", "app", "lib/armv7", "lib/aarch64"):
            assert installed.container.exists("%s/%s" % (base, entry))

    def test_bundled_armv7_runtime_is_the_one_that_runs(self, installed):
        """spruce ships no interpreter: common.sh runs the SPRUCE_PYTHON that
        appEnv.sh names."""
        result = installed.container.exec(
            "cd %s && . ./common.sh && prepare_env >/dev/null 2>&1 && "
            'resolve_python_bin && echo "$RESOLVED_PYTHON_BIN"' % installed.device.base_dir,
            check=True,
        )
        assert result.stdout.strip().splitlines()[-1] == "/usr/bin/python3"

    def test_common_sh_exports_the_bundled_environment(self, installed):
        result = installed.container.exec(
            "cd %s && . ./common.sh && prepare_env >/dev/null 2>&1 && "
            'printf "%%s\\n%%s\\n" "$RAOFFLINEPROXY_CONFIG_DIR" '
            '"$RAOFFLINEPROXY_RETROARCH_CFG"' % installed.device.base_dir,
            check=True,
        )
        config_dir, retroarch_cfg = result.stdout.strip().splitlines()[:2]
        assert config_dir == installed.device.config_dir
        assert retroarch_cfg == installed.device.retroarch_cfg


class TestSpruceSpecific:
    def test_cache_rom_json_is_what_spruce_parses(self, installed):
        """spruce's raproxyCacheRom.sh reads "message" from the last line, strips "Cached " and
        looks that title up in cached-games to find the game id."""
        result = installed.cli.run("cache-rom --path %s --json" % installed.rom, check=True)

        payload = json.loads(result.stdout.strip().splitlines()[-1])
        assert payload["success"] is True
        assert payload["queued"] is False
        assert payload["message"].startswith("Cached ")
        title = payload["message"][len("Cached "):]
        listing = installed.cli.run("cached-games", check=True).stdout.splitlines()
        assert any(
            line.startswith(title + " (") and line.endswith("##GAMEID:1447") for line in listing
        )

    def test_detects_spruce_and_not_onion(self, installed):
        """spruce reuses Onion's App/ layout, so the version files are the only
        thing separating them."""
        probe = installed.container.exec(
            "cd %s && . ./common.sh && prepare_env >/dev/null 2>&1 && "
            'resolve_python_bin && "$RESOLVED_PYTHON_BIN" -c '
            "'from raofflineproxy.platforms import allium, onion, spruce; "
            "print(spruce.PLATFORM.detect(), onion.PLATFORM.detect(), "
            "allium.PLATFORM.detect())'" % installed.device.base_dir,
            check=True,
        )
        assert probe.stdout.strip().splitlines()[-1] == "True False False"

    def test_onion_version_file_wins_when_both_markers_exist(self, installed):
        """Reinstalling Onion over a card that once ran spruce leaves
        /mnt/SDCARD/spruce behind; onionVersion settles the tie."""
        installed.container.exec(
            "mkdir -p /mnt/SDCARD/.tmp_update/onionVersion && "
            "echo 'v4.4.0-beta-20260120' > "
            "/mnt/SDCARD/.tmp_update/onionVersion/version.txt",
            check=True,
        )
        probe = installed.container.exec(
            "cd %s && . ./common.sh && prepare_env >/dev/null 2>&1 && "
            'resolve_python_bin && "$RESOLVED_PYTHON_BIN" -c '
            "'from raofflineproxy.platforms import onion, spruce; "
            "print(spruce.PLATFORM.detect(), onion.PLATFORM.detect())'"
            % installed.device.base_dir,
            check=True,
        )
        assert probe.stdout.strip().splitlines()[-1] == "False True"

    def test_proxy_moves_off_8080_because_sftpgo_owns_it(self, installed):
        """spruce ships SFTPGo bound to 0.0.0.0:8080, so the usual default can
        never bind and default_proxy_port() returns 8099 instead."""
        installed.cli.run("start-proxy", check=True)
        cfg = installed.container.read_file(installed.device.retroarch_cfg)
        assert 'cheevos_custom_host = "127.0.0.1:8099"' in cfg

    def test_patches_the_per_platform_config_not_the_legacy_one(self, installed):
        """spruce launches RetroArch with --config, so .retroarch/retroarch.cfg
        is never read and patching it would be a no-op on device."""
        installed.cli.run("start-proxy", check=True)

        patched = installed.container.read_file(installed.device.retroarch_cfg)
        assert 'cheevos_custom_host = "%s"' % installed.device.proxy_value in patched

        legacy = installed.container.read_file(LEGACY_CFG)
        assert "cheevos_custom_host" not in legacy

    def test_platform_resolves_to_miyoomini_by_default(self, installed):
        probe = installed.container.exec(
            "cd %s && . ./common.sh && prepare_env >/dev/null 2>&1 && "
            'resolve_python_bin && "$RESOLVED_PYTHON_BIN" -c '
            "'from raofflineproxy.platforms import spruce; "
            "print(spruce.device_name()); print(spruce.retroarch_cfg())'"
            % installed.device.base_dir,
            check=True,
        )
        lines = probe.stdout.strip().splitlines()
        assert lines[-2] == "MiyooMini"
        assert lines[-1] == RA_CONFIG_DIR + "/retroarch-MiyooMini.cfg"

    def test_boot_hook_is_inserted_into_the_updater(self, installed):
        """spruce has no drop-in boot directory: .tmp_update/updater is the whole
        entry point and it dispatches without returning, so the hook goes in
        above the dispatch."""
        original = installed.container.read_file(installed.device.boot_hook)
        installed.cli.run("enable-autostart", check=True)
        patched = installed.container.read_file(installed.device.boot_hook)

        assert patched != original
        assert "autostart-launch.sh" in patched
        assert patched.startswith("#!")


class TestOnlineHardcore(OnlineHardcoreChecks):
    pass


class TestUsageStats(UsageStatsChecks):
    EXPECTED_OS = "spruce"

    def grant_consent(self, installed) -> None:
        # spruce has no menu of ours: its own UI asks and stores the answer through the CLI.
        output = installed.cli.run("usage-stats-status --json", check=True).stdout
        status = json.loads(output.strip().splitlines()[-1])
        assert status["consent"] is None
        assert status["accept"] == "Share statistics"
        installed.cli.run("enable-usage-stats", check=True)
        status_line = installed.cli.run("usage-stats-status", check=True).stdout.strip().splitlines()[-1]
        assert status_line == "enabled"
