from __future__ import annotations

import time
from contextlib import contextmanager

import pytest

from app.e2e.harness.rcheevos_host import HostEmulator
from app.e2e.harness.session import (
    APP_PACKAGE,
    PROXY_VALUE,
    START_LABEL,
    AndroidSession,
    retroarch_cfg,
    wait_until,
)
from app.e2e.conftest import HOST_PROXY_PORT

HARDCORE_KEY = "cheevos_hardcore_mode_enable"
CUSTOM_HOST_KEY = "cheevos_custom_host"
SETTINGS_PACKAGE = "com.android.settings"
SHELL_DATA_ACCESS_SDK = 31
ADB_SETUP_NOTIFICATION_ID = 4120
# Part of the app's hint to turn Wireless debugging off and on, shown when it cannot find it.
RESTART_HINT = "cannot find it"


@contextmanager
def wireless_session(device, fake_ra, force_pairing: bool = False):
    fake_ra.reset()
    session = AndroidSession(device, fake_ra, HostEmulator(HOST_PROXY_PORT))
    session.reset_for_wireless_debugging(force_pairing)
    session.enable_wireless_debugging()
    session.launch()
    try:
        yield session
    finally:
        session.teardown()
        device.force_stop(SETTINGS_PACKAGE)


# Wireless debugging stays on between tests: each restart opens a new port, and an
# emulator can keep announcing the old one only.
@pytest.fixture(scope="module", autouse=True)
def wireless_debugging_off_afterwards(device):
    if device.sdk_int() < SHELL_DATA_ACCESS_SDK:
        pytest.skip("the ADB shell of Android 11 cannot reach Android/data")
    yield
    device.set_wireless_debugging(False)


@pytest.fixture
def wireless(device, fake_ra):
    with wireless_session(device, fake_ra) as session:
        yield session


@pytest.fixture
def unpaired(device, fake_ra):
    device.force_stop(SETTINGS_PACKAGE)
    device.enable_developer_options()
    with wireless_session(device, fake_ra, force_pairing=True) as session:
        yield session


def wait_for_adb_setup(session: AndroidSession, app_turns_it_on: bool = False) -> None:
    """Android 12 often misses an older Wireless debugging announcement. The app then asks the
    user to turn Wireless debugging off and on, and the test does that once, like a user would.
    A loaded emulator can also lose its Wi-Fi, which switches Wireless debugging off; the user
    turns it on again then, unless the app is meant to do it itself."""
    restarted = False

    def running_or_follow_hint():
        nonlocal restarted
        if session.proxy_service_running():
            return True
        if not app_turns_it_on and not session.device.wireless_debugging_enabled():
            session.enable_wireless_debugging()
            return False
        if not restarted:
            notification = session.device.notification(APP_PACKAGE, ADB_SETUP_NOTIFICATION_ID)
            if notification and RESTART_HINT in (notification[1] or ""):
                restarted = True
                session.device.set_wireless_debugging(False)
                time.sleep(2)
                session.enable_wireless_debugging()
        return False

    try:
        wait_until(running_or_follow_hint, 120, message="ProxyService running")
    except AssertionError as error:
        lines = [line for line in session.device.logcat().splitlines() if "RAProxy/Adb" in line]
        raise AssertionError("%s\n%s" % (error, "\n".join(lines[-40:]))) from error


def start_with_adb_setup(session: AndroidSession) -> None:
    session.tap_proxy_toggle(START_LABEL)
    session.tap_dialog_button(2, "Cancel")
    wait_for_adb_setup(session)


class TestWirelessDebugging:
    def test_start_patches_retroarch_cfg_over_adb(self, wireless):
        start_with_adb_setup(wireless)

        assert wireless.adb_cfg_value(CUSTOM_HOST_KEY) == PROXY_VALUE
        assert wireless.adb_cfg_value(HARDCORE_KEY) == "false"
        assert wireless.adb_backup() == retroarch_cfg(hardcore=True)

    def test_stop_restores_and_start_patches_through_the_helper(self, wireless):
        start_with_adb_setup(wireless)
        assert wireless.helper_running()

        wireless.device.clear_logcat()
        wireless.stop_proxy()

        wait_until(
            lambda: wireless.adb_cfg_value(CUSTOM_HOST_KEY) == "",
            60,
            message="retroarch.cfg restored on stop",
        )
        assert wireless.adb_cfg_value(HARDCORE_KEY) == "true"

        wireless.tap_proxy_toggle(START_LABEL)

        wireless.wait_for_proxy_started()
        assert wireless.adb_cfg_value(CUSTOM_HOST_KEY) == PROXY_VALUE
        assert wireless.adb_cfg_value(HARDCORE_KEY) == "false"
        assert "RAProxy/AdbSetup" not in wireless.device.logcat()

    def test_after_a_restart_stop_and_start_turn_wireless_debugging_on_by_themselves(self, wireless):
        start_with_adb_setup(wireless)
        assert wireless.has_secure_settings_permission()

        wireless.simulate_restart()
        wireless.device.clear_logcat()
        wireless.stop_proxy()

        wait_until(
            lambda: wireless.adb_cfg_value(CUSTOM_HOST_KEY) == "",
            60,
            message="retroarch.cfg restored on stop",
        )
        assert wireless.adb_cfg_value(HARDCORE_KEY) == "true"
        wait_until(
            lambda: not wireless.device.wireless_debugging_enabled(),
            30,
            message="Wireless debugging off again after restoring",
        )
        assert "AdbSwitch: turned on: true" in wireless.device.logcat()

        wireless.simulate_restart()
        wireless.device.clear_logcat()
        wireless.tap_proxy_toggle(START_LABEL)

        wait_for_adb_setup(wireless, app_turns_it_on=True)
        assert wireless.adb_cfg_value(CUSTOM_HOST_KEY) == PROXY_VALUE
        assert wireless.adb_cfg_value(HARDCORE_KEY) == "false"
        assert wireless.helper_running()
        wait_until(
            lambda: not wireless.device.wireless_debugging_enabled(),
            30,
            message="Wireless debugging off again after patching",
        )
        assert "AdbSwitch: turned on: true" in wireless.device.logcat()

    def test_switching_the_feature_off_restores_and_stops_the_helper(self, wireless):
        start_with_adb_setup(wireless)
        wireless.stop_proxy()
        wait_until(
            lambda: wireless.adb_cfg_value(CUSTOM_HOST_KEY) == "",
            60,
            message="retroarch.cfg restored on stop",
        )
        wireless.open_settings()

        wireless.ui.tap(wireless.ui.scroll_to("cb_wireless_debugging"))

        wait_until(
            lambda: 'name="wireless_debugging_patching" value="false"' in wireless.prefs(),
            30,
            message="Wireless debugging patching switched off",
        )
        assert wireless.adb_cfg_value(CUSTOM_HOST_KEY) == ""
        assert wireless.adb_cfg_value(HARDCORE_KEY) == "true"
        wait_until(lambda: not wireless.helper_running(), 30, message="helper stopped")
        assert not wireless.has_secure_settings_permission()


class TestWirelessDebuggingPairing:
    def test_pairs_with_the_code_from_settings_then_patches(self, unpaired):
        unpaired.tap_proxy_toggle(START_LABEL)
        unpaired.tap_dialog_button(1, "Open Developer options")

        unpaired.enter_pairing_code(unpaired.show_pairing_code())

        wait_for_adb_setup(unpaired)
        assert unpaired.adb_cfg_value(CUSTOM_HOST_KEY) == PROXY_VALUE
        assert "pair result=true" in unpaired.device.logcat()
