from __future__ import annotations

from contextlib import contextmanager

import pytest

from app.e2e.harness.rcheevos_host import HostEmulator
from app.e2e.harness.session import (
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


def wait_for_adb_setup(session: AndroidSession) -> None:
    try:
        wait_until(session.proxy_service_running, 120, message="ProxyService running")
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

    def test_patch_survives_stop_and_the_next_start_needs_no_adb(self, wireless):
        start_with_adb_setup(wireless)
        wireless.stop_proxy()

        assert wireless.adb_cfg_value(CUSTOM_HOST_KEY) == PROXY_VALUE

        wireless.device.clear_logcat()
        wireless.tap_proxy_toggle(START_LABEL)

        wireless.wait_for_proxy_started()
        assert "RAProxy/AdbSetup" not in wireless.device.logcat()

    def test_switching_the_feature_off_reverts_over_adb(self, wireless):
        start_with_adb_setup(wireless)
        wireless.stop_proxy()
        wireless.open_settings()

        wireless.ui.tap(wireless.ui.scroll_to("cb_wireless_debugging"))

        wait_until(
            lambda: wireless.adb_cfg_value(CUSTOM_HOST_KEY) == "",
            120,
            message="retroarch.cfg reverted",
        )
        assert wireless.adb_cfg_value(HARDCORE_KEY) == "true"
        wait_until(
            lambda: 'name="wireless_debugging_patching" value="false"' in wireless.prefs(),
            30,
            message="Wireless debugging patching switched off",
        )


class TestWirelessDebuggingPairing:
    def test_pairs_with_the_code_from_settings_then_patches(self, unpaired):
        unpaired.tap_proxy_toggle(START_LABEL)
        unpaired.tap_dialog_button(1, "Open Developer options")

        unpaired.enter_pairing_code(unpaired.show_pairing_code())

        wait_for_adb_setup(unpaired)
        assert unpaired.adb_cfg_value(CUSTOM_HOST_KEY) == PROXY_VALUE
        assert "pair result=true" in unpaired.device.logcat()
