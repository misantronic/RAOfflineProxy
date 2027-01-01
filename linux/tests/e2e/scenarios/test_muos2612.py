from __future__ import annotations

import pytest

from linux.tests.e2e.scenarios.test_muos_lifecycle import (
    CUSTOM_HOST_KEY,
    HARDCORE_KEY,
    MSLUG_HASH,
    TOKEN,
    USER,
    USER_INIT,
    cfg_value,
)

LIBPACK_DIR = "/run/libpack-lib"
# Debian's SDL2 2.26 stands in for muOS's own 2.28: both are older than the 2.32 the
# bundled pygame-ce was built with and refuses to go below.
SYSTEM_SDL_REVISION = "2.26.5"
FRONTEND_LOG = "/tmp/frontend.log"
# Argument, library path, then whatever leaked from the app's own environment.
CLEAN_FRONTEND_START = "appmenu|%s|" % LIBPACK_DIR


@pytest.fixture
def installed(muos2612):
    muos2612.install()
    muos2612.rom = muos2612.stage_rom("mslug.7z")
    return muos2612


def open_menu(session, env: str = "", seconds: int = 15):
    return session.container.exec(
        "export LD_LIBRARY_PATH=%s; %s timeout %d sh %s/mux_launch.sh"
        % (LIBPACK_DIR, env, seconds, session.device.base_dir),
        timeout=seconds + 60,
    )


def frontend_starts(session) -> list[str]:
    """The frontend starts detached, so wait for the first start and for a wrong second one."""
    wait = "for _ in $(seq 20); do [ -s %s ] && break; sleep 0.5; done; sleep 2; cat %s 2>/dev/null"
    return session.container.exec(wait % (FRONTEND_LOG, FRONTEND_LOG)).stdout.splitlines()


class TestMenu:
    def test_image_has_no_plain_python(self, installed):
        assert not installed.container.exists("/usr/bin/python")

    def test_menu_opens_with_the_system_sdl(self, installed):
        open_menu(installed, env="SDL_VIDEODRIVER=dummy")

        log = installed.container.read_file(installed.device.config_dir + "/menu-sdl.log")
        assert "start python=3.15" in log
        revision = [line for line in log.splitlines() if "sdl preload=" in line]
        assert len(revision) == 1 and SYSTEM_SDL_REVISION in revision[0]
        assert "display set_mode surface_size=" in log
        assert "Traceback" not in log

    def test_failed_menu_brings_the_frontend_back_once(self, installed):
        """No usable display: the menu gives up and must not leave a black screen."""
        open_menu(installed, seconds=40)

        assert frontend_starts(installed) == [CLEAN_FRONTEND_START]

    def test_menu_that_never_starts_brings_the_frontend_back(self, installed):
        installed.container.exec("rm -rf %s/app" % installed.device.base_dir, check=True)
        open_menu(installed, seconds=40)

        assert frontend_starts(installed) == [CLEAN_FRONTEND_START]


class TestAutostart:
    def test_enable_autostart_uses_the_startup_hook_folder(self, installed):
        installed.cli.run("enable-autostart", check=True)

        assert installed.cli.autostart_enabled()
        assert installed.container.is_executable(installed.device.boot_hook)
        assert not installed.container.exists("/run/muos/storage/init/raofflineproxy.sh")
        assert installed.container.read_file(USER_INIT).strip() == "1"

    def test_startup_hook_starts_the_proxy(self, installed):
        installed.cli.run("enable-autostart", check=True)
        installed.container.exec("sh %s" % installed.device.boot_hook, check=True)

        assert installed.cli.service_running()
        installed.cli.run("stop-proxy")


class TestProxy:
    def test_start_play_and_stop(self, installed):
        installed.cli.run("start-proxy", check=True)
        cfg = installed.container.read_file(installed.device.retroarch_cfg)
        assert cfg_value(cfg, CUSTOM_HOST_KEY) == installed.device.proxy_value

        installed.emulator.boot_sequence(USER, TOKEN, MSLUG_HASH)
        assert installed.cli.cached_game_count() == 1

        installed.cli.run("stop-proxy", check=True)
        cfg = installed.container.read_file(installed.device.retroarch_cfg)
        assert cfg_value(cfg, CUSTOM_HOST_KEY) == ""
        assert cfg_value(cfg, HARDCORE_KEY) == "true"

    def test_cache_rom_hashes_with_the_native_library(self, installed):
        result = installed.cli.run("cache-rom --path %s" % installed.rom, check=True)
        assert "Metal Slug" in result.stdout


class TestUninstall:
    def test_uninstall_leaves_nothing_behind(self, installed):
        installed.cli.run("enable-autostart", check=True)
        installed.uninstall()

        for path in installed.device.residue_paths:
            assert not installed.container.exists(path), "residue left at %s" % path

    def test_uninstall_from_the_menu_restarts_a_clean_frontend(self, installed):
        installed.container.exec(
            "LD_LIBRARY_PATH=/app RAOFFLINEPROXY_SYSTEM_LD_LIBRARY_PATH=%s "
            "PYTHONPATH=/app PYTHONSAFEPATH=1 MALLOC_ARENA_MAX=2 %s"
            % (LIBPACK_DIR, installed.device.uninstall_path),
            check=True,
        )
        assert frontend_starts(installed) == [CLEAN_FRONTEND_START]
