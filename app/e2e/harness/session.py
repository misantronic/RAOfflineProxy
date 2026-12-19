from __future__ import annotations

import json
import re
import sqlite3
import tempfile
import time
from pathlib import Path

from app.e2e.harness.device import AndroidDevice
from app.e2e.harness.fake_ra_host import HostFakeRa
from app.e2e.harness.rcheevos_host import HostEmulator
from app.e2e.harness.ui import Ui, UiNotFound

APP_PACKAGE = "com.raofflineproxy"
MAIN_ACTIVITY = APP_PACKAGE + "/.ui.MainActivity"
PROXY_SERVICE = ".service.ProxyService"
PROXY_NOTIFICATION_ID = 1
PREFS_FILE = "shared_prefs/ra_proxy_prefs.xml"
WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"
HELPER_PROCESS = "raop_helper"

CONFIG_URI = "content://%s.config" % APP_PACKAGE
CLIENT_PACKAGE = "com.raofflineproxy.e2e.client"
CLIENT_RECEIVER = CLIENT_PACKAGE + "/.ControlReceiver"
CONTROL_PERMISSION = APP_PACKAGE + ".permission.CONTROL_PROXY"
CONTROL_OUTPUT = re.compile(r'-> result=(\S+) status=(\{.*\})"')

FLYCAST_PACKAGE = "com.flycast.emulator"
FLYCAST_HOST_OVERRIDE_FILE = "files/host_override"

RETROARCH_DIR = "/storage/emulated/0/RetroArch"
RETROARCH_CFG = RETROARCH_DIR + "/retroarch.cfg"
RETROARCH_BACKUP = RETROARCH_DIR + "/retroarch.raofflineproxy.cfg"

# Where Wireless debugging patching looks: only the ADB shell can reach it.
RETROARCH_ADB_DIR = "/storage/emulated/0/Android/data/com.retroarch/files"
RETROARCH_ADB_CFG = RETROARCH_ADB_DIR + "/retroarch.cfg"
RETROARCH_ADB_BACKUP = RETROARCH_ADB_DIR + "/retroarch.raofflineproxy.cfg"

PROXY_PORT = 8080
PROXY_VALUE = "127.0.0.1:%d" % PROXY_PORT
PROXY_BASE = "http://" + PROXY_VALUE

USER = "testuser"
TOKEN = "tok-testuser-000000000001"

WIRELESS_DEBUGGING_ROW = "Wireless debugging"
WIRELESS_DEBUGGING_SWITCH = "Use wireless debugging"
PAIRING_ROW = "Pair device with pairing code"
PAIRING_FAILED_BUTTON = "OK"

START_LABEL = "Start proxy"
STOP_LABEL = "Stop proxy"

# The toolbar toggle rather than the home button: Android 15+ swaps the home
# button for "Manual Emulator Setup" whenever a config-file emulator is installed.
PROXY_TOGGLE = "action_proxy_root"
PROXY_TOGGLE_LABEL = "tv_proxy_label"

# Update checks, the smart-cache prompt and the usage-stats consent would reach
# the internet or pop a dialog over the proxy toggle; the support button only
# adds noise to dumps. Declined consent also keeps every other scenario from
# reporting usage stats to the fake server.
SEEDED_PREFS = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="app_update_check_enabled" value="false" />
    <boolean name="enable_smart_caching" value="false" />
    <boolean name="hide_support_button" value="true" />
    <boolean name="support_prompt_disabled" value="true" />
    <boolean name="usage_stats_consent" value="false" />
</map>
"""

# The same seed with usage stats agreed to (consent version 2), for the scenario
# that checks what a report contains.
CONSENTED_PREFS = SEEDED_PREFS.replace(
    '<boolean name="usage_stats_consent" value="false" />',
    '<boolean name="usage_stats_consent" value="true" />\n'
    '    <int name="usage_stats_consent_version" value="2" />',
)

def retroarch_cfg(hardcore: bool, custom_host: str = "") -> str:
    return (
        'cheevos_enable = "true"\n'
        'cheevos_username = "%s"\n'
        'cheevos_token = "%s"\n'
        'cheevos_hardcore_mode_enable = "%s"\n'
        'cheevos_custom_host = "%s"\n'
        'video_driver = "vulkan"\n'
    ) % (USER, TOKEN, "true" if hardcore else "false", custom_host)


DATABASE_FILE = "databases/raofflineproxy.db"
LOGIN_KEY_PREFIX = "login2::"


def read_cached_login(database_dir: Path) -> dict | None:
    """The cached login row of an app database copied into database_dir, or None."""
    database = database_dir / "raofflineproxy.db"
    if not database.exists():
        return None
    try:
        connection = sqlite3.connect(str(database))
        try:
            row = connection.execute(
                "SELECT cacheKey, responseBody FROM api_cache WHERE cacheKey LIKE ?",
                (LOGIN_KEY_PREFIX + "%",),
            ).fetchone()
        finally:
            connection.close()
        if row is None:
            return None
        body = json.loads(row[1])
    except (sqlite3.Error, ValueError):
        return None
    return {"user": body.get("User"), "token": body.get("Token")}


def cfg_value(content: str, key: str) -> str | None:
    match = re.search(
        r'^\s*%s\s*=\s*"(.*)"\s*$' % re.escape(key), content or "", re.MULTILINE
    )
    return match.group(1) if match else None


def parse_control_output(output: str) -> tuple:
    """(result, status) from the automation client's broadcast result."""
    match = CONTROL_OUTPUT.search(output)
    if match is None:
        raise AssertionError("unexpected automation client output: %s" % output.strip())
    result = None if match.group(1) == "null" else match.group(1)
    return result, json.loads(match.group(2))


def wait_until(predicate, timeout: float, interval: float = 1.0, message: str = "condition"):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    raise AssertionError("timed out after %.0fs waiting for %s (last=%r)" % (timeout, message, last))


class AndroidSession:
    """One test's view of the app: fresh data, seeded config, driven through the UI."""

    def __init__(self, device: AndroidDevice, ra: HostFakeRa, emulator: HostEmulator) -> None:
        self.device = device
        self.ra = ra
        self.emulator = emulator
        self.emulator.restore_forward = device.restore_forwards
        self.ui = Ui(device.adb, APP_PACKAGE)

    def reset(self, hardcore: bool = True) -> None:
        self.device.restore_forwards()
        self.device.set_airplane_mode(False)
        self.device.clear_logcat()
        self.device.clear_data(APP_PACKAGE)
        self.device.remove_app_file(FLYCAST_PACKAGE, FLYCAST_HOST_OVERRIDE_FILE)
        self.device.allow_all_files_access(APP_PACKAGE)
        if self.device.sdk_int() >= 33:
            self.device.grant(APP_PACKAGE, "android.permission.POST_NOTIFICATIONS")
        self.device.grant(CLIENT_PACKAGE, CONTROL_PERMISSION)
        self.device.write_app_file(APP_PACKAGE, PREFS_FILE, SEEDED_PREFS)
        self.device.remove(RETROARCH_BACKUP)
        self.seed_cfg(hardcore=hardcore)

    def reset_for_wireless_debugging(self, force_pairing: bool = False) -> None:
        """Wireless debugging switched on in the app, which gets no file access of its own."""
        self.reset()
        self.device.deny_all_files_access(APP_PACKAGE)
        # Wireless debugging only exists with Developer options on, and the app checks for them
        # before it turns Wireless debugging on by itself.
        self.device.adb.shell("settings put global development_settings_enabled 1")
        self.device.adb.shell("pm revoke %s %s" % (APP_PACKAGE, WRITE_SECURE_SETTINGS), check=False)
        # A helper from an earlier test would still answer pidof after this test stopped its own.
        self.device.adb.shell("kill $(pidof %s)" % HELPER_PROCESS, check=False)
        self.device.remove(RETROARCH_ADB_BACKUP)
        self.device.write_file(RETROARCH_ADB_CFG, retroarch_cfg(hardcore=True))
        flags = '    <boolean name="wireless_debugging_patching" value="true" />\n'
        if force_pairing:
            flags += '    <boolean name="e2e_force_adb_pairing" value="true" />\n'
        self.device.write_app_file(APP_PACKAGE, PREFS_FILE, SEEDED_PREFS.replace("</map>", flags + "</map>"))

    def enable_wireless_debugging(self) -> None:
        """Needs Wi-Fi, and Android asks once per network before it lets the setting stay on."""
        if self.device.wireless_debugging_enabled():
            return
        self.device.wait_for_wifi()
        self.device.set_wireless_debugging(True)

        def enabled_after_consent():
            allow = self.ui.find("android:id/button1")
            if allow is None:
                if self.device.wireless_debugging_enabled():
                    return True
                self.device.wait_for_wifi()
                self.device.set_wireless_debugging(True)
                return False
            always = self.ui.find("android:id/alwaysUse")
            if always is not None and always.get("checked") != "true":
                self.ui.tap(always)
            self.ui.tap(allow)
            return False

        wait_until(enabled_after_consent, 90, message="Wireless debugging on")

    def show_pairing_code(self) -> str:
        """From Developer options to Android's pairing dialog, which has to stay open."""
        self.ui.tap(self.ui.scroll_to_text(WIRELESS_DEBUGGING_ROW))
        deadline = time.time() + 120
        while True:
            self.ui.tap(self.wait_for_pairing_row())
            while time.time() < deadline:
                node = self.ui.find("com.android.settings:id/pairing_code")
                if node is not None:
                    return node["text"]
                failed = self.ui.find("android:id/button1", PAIRING_FAILED_BUTTON)
                if failed is not None:
                    self.ui.tap(failed)
                    break
                time.sleep(1.0)
            else:
                raise UiNotFound("the pairing dialog never showed a code")

    def wait_for_pairing_row(self, timeout: float = 120.0) -> dict:
        """The row only exists while Wireless debugging is on, and a loaded emulator can lose its
        Wi-Fi, which switches it off. A user would switch it on again and go on."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            root = self.ui.dump()
            texts = set() if root is None else {node.get("text") for node in root.iter("node")}
            if PAIRING_ROW in texts:
                return self.ui.wait_until_still("text", PAIRING_ROW)
            if WIRELESS_DEBUGGING_SWITCH in texts and not self.device.wireless_debugging_enabled():
                self.enable_wireless_debugging()
            elif WIRELESS_DEBUGGING_SWITCH in texts:
                self.ui.swipe_up()
            elif WIRELESS_DEBUGGING_SWITCH not in texts and WIRELESS_DEBUGGING_ROW in texts:
                self.ui.tap(self.ui.wait_until_still("text", WIRELESS_DEBUGGING_ROW))
            time.sleep(1.0)
        raise UiNotFound("%r never showed up" % PAIRING_ROW)

    def enter_pairing_code(self, code: str) -> None:
        """Types the code into the app's notification, the way a user has to."""
        self.device.adb.shell("cmd statusbar expand-notifications")
        self.ui.tap(self.ui.wait_for_attribute("text", "Enter pairing code"))
        self.ui.wait_for("com.android.systemui:id/remote_input_text")
        self.type_exactly(code)
        self.ui.tap(self.ui.wait_for("com.android.systemui:id/remote_input_send", enabled=True))
        self.device.adb.shell("cmd statusbar collapse")

    def type_exactly(self, code: str, attempts: int = 3) -> None:
        """`input text` can lose or reorder keys on a loaded emulator. A user sees that and types
        again, so the field is checked against the code before anything is sent."""
        field = "com.android.systemui:id/remote_input_text"
        shown = None
        for _ in range(attempts):
            self.device.input_text(code)
            deadline = time.time() + 10
            while time.time() < deadline:
                node = self.ui.find(field)
                shown = None if node is None else node.get("text")
                if shown == code:
                    return
                time.sleep(1.0)
            self.device.press("KEYCODE_MOVE_END")
            for _ in range(len(shown or code) + 2):
                self.device.press("KEYCODE_DEL")
        raise AssertionError("the pairing field never held %r; last text: %r" % (code, shown))

    def open_settings(self) -> None:
        self.ui.tap(self.ui.wait_for_attribute("content-desc", "Open navigation drawer"))
        self.ui.tap(self.ui.wait_for_attribute("text", "Settings"))

    def adb_cfg(self) -> str:
        return self.device.read_file(RETROARCH_ADB_CFG) or ""

    def adb_cfg_value(self, key: str) -> str | None:
        return cfg_value(self.adb_cfg(), key)

    def adb_backup(self) -> str | None:
        return self.device.read_file(RETROARCH_ADB_BACKUP)

    def seed_cfg(self, hardcore: bool) -> None:
        self.device.write_file(RETROARCH_CFG, retroarch_cfg(hardcore))

    def disable_emulator(self, pref_key: str) -> None:
        """Turns one emulator off in the seeded prefs. Call before launch()."""
        flag = '    <boolean name="%s" value="false" />\n' % pref_key
        self.device.write_app_file(APP_PACKAGE, PREFS_FILE, SEEDED_PREFS.replace("</map>", flag + "</map>"))

    def cached_login(self) -> dict | None:
        with tempfile.TemporaryDirectory() as directory:
            for suffix in ("", "-wal", "-shm"):
                data = self.device.pull_app_file(APP_PACKAGE, DATABASE_FILE + suffix)
                if data is not None:
                    (Path(directory) / ("raofflineproxy.db" + suffix)).write_bytes(data)
            return read_cached_login(Path(directory))

    def wait_for_dialog_button(self, button: int, text: str, timeout: float = 60.0) -> dict:
        return self.ui.wait_for("android:id/button%d" % button, text=text, timeout=timeout)

    def tap_dialog_button(self, button: int, text: str) -> None:
        self.ui.tap(self.wait_for_dialog_button(button, text))

    def tap_start_and_wait_for_login_choice(self) -> None:
        self.tap_proxy_toggle(START_LABEL)
        self.wait_for_dialog_button(2, "Start without")

    def has_secure_settings_permission(self) -> bool:
        dump = self.device.adb.shell("dumpsys package %s" % APP_PACKAGE).stdout
        return "%s: granted=true" % WRITE_SECURE_SETTINGS in dump

    def helper_running(self) -> bool:
        return self.device.adb.shell("pidof %s" % HELPER_PROCESS, check=False).stdout.strip() != ""

    def simulate_restart(self) -> None:
        """What a restart takes away: the helper and Wireless debugging."""
        self.device.adb.shell("kill $(pidof %s)" % HELPER_PROCESS, check=False)
        self.device.set_wireless_debugging(False)
        wait_until(lambda: not self.helper_running(), 10, message="helper stopped")
        wait_until(lambda: not self.device.wireless_debugging_enabled(), 10, message="Wireless debugging off")

    def wait_for_proxy_started(self) -> None:
        wait_until(self.proxy_service_running, 60, message="ProxyService running")
        self.wait_for_proxy_toggle(STOP_LABEL)

    def fill_login_form(self, username: str, password: str) -> None:
        # In landscape the soft keyboard goes fullscreen over the form, so the second field
        # cannot be tapped: Tab moves on, and the keyboard is hidden before Save is tapped.
        self.ui.tap(self.ui.wait_for("et_manual_credentials_username", timeout=60))
        self.device.input_text(username)
        self.device.press("KEYCODE_TAB")
        self.device.input_text(password)
        self.device.hide_keyboard()

    def background_and_return(self) -> None:
        self.device.adb.shell("input keyevent KEYCODE_HOME")
        time.sleep(1.0)
        self.device.launch(MAIN_ACTIVITY)

    def launch(self) -> None:
        self.device.launch(MAIN_ACTIVITY)
        self.device.lock_landscape()
        self.ui.wait_for_landscape()
        self.wait_for_proxy_toggle(START_LABEL, timeout=90)

    def seed_usage_consent(self) -> None:
        self.device.force_stop(APP_PACKAGE)
        self.device.write_app_file(APP_PACKAGE, PREFS_FILE, CONSENTED_PREFS)

    def relaunch(self) -> None:
        """A fresh app start, which is one of the usage report's triggers."""
        self.device.force_stop(APP_PACKAGE)
        self.device.launch(MAIN_ACTIVITY)

    def teardown(self) -> None:
        self.device.set_airplane_mode(False)
        self.device.force_stop(APP_PACKAGE)

    def cfg(self) -> str:
        return self.device.read_file(RETROARCH_CFG) or ""

    def cfg_value(self, key: str) -> str | None:
        return cfg_value(self.cfg(), key)

    def backup(self) -> str | None:
        return self.device.read_file(RETROARCH_BACKUP)

    def flycast_host_override(self) -> str | None:
        content = self.device.read_app_file(FLYCAST_PACKAGE, FLYCAST_HOST_OVERRIDE_FILE)
        return None if content is None else content.strip()

    def proxy_service_running(self) -> bool:
        return self.device.service_running(APP_PACKAGE, PROXY_SERVICE)

    def notification(self) -> tuple | None:
        return self.device.notification(APP_PACKAGE, PROXY_NOTIFICATION_ID)

    def _wait_for_notification(self, matches, timeout: float, message: str) -> tuple:
        seen = []

        def matching_notification():
            notification = self.notification()
            seen[:] = [notification]
            return notification if notification and matches(notification) else None

        try:
            return wait_until(matching_notification, timeout, message=message)
        except AssertionError as error:
            raise AssertionError("%s; the notification was %r" % (error, seen[0] if seen else None)) from error

    def wait_for_notification_title(self, title: str, timeout: float = 120.0) -> tuple:
        return self._wait_for_notification(
            lambda notification: notification[0] == title,
            timeout,
            "notification title %r" % title,
        )

    def wait_for_notification_text(self, fragment: str, timeout: float = 120.0) -> tuple:
        return self._wait_for_notification(
            lambda notification: fragment in (notification[1] or ""),
            timeout,
            "notification text containing %r" % fragment,
        )

    def wait_for_proxy_toggle(self, label: str, timeout: float = 60.0) -> dict:
        self.ui.wait_for(PROXY_TOGGLE_LABEL, text=label, timeout=timeout)
        return self.ui.wait_for(PROXY_TOGGLE, enabled=True, timeout=timeout)

    def tap_proxy_toggle(self, label: str) -> None:
        self.ui.tap(self.wait_for_proxy_toggle(label))

    def start_proxy(self) -> None:
        self.tap_proxy_toggle(START_LABEL)
        wait_until(self.proxy_service_running, 60, message="ProxyService running")
        wait_until(
            lambda: self.cfg_value("cheevos_custom_host") == PROXY_VALUE,
            60,
            message="retroarch.cfg patched",
        )
        self.wait_for_proxy_toggle(STOP_LABEL)

    def stop_proxy(self) -> None:
        self.tap_proxy_toggle(STOP_LABEL)
        wait_until(lambda: not self.proxy_service_running(), 60, message="ProxyService stopped")
        self.ui.wait_for(PROXY_TOGGLE_LABEL, text=START_LABEL, timeout=60)

    def wait_until_online(self, timeout: float = 120.0) -> None:
        self.wait_for_notification_title("Online", timeout)

    def go_offline(self, timeout: float = 120.0) -> None:
        self.device.set_airplane_mode(True)
        self.wait_for_notification_title("Offline", timeout)

    def go_online(self, timeout: float = 180.0) -> None:
        self.device.set_airplane_mode(False)
        self.wait_until_online(timeout)

    def control(self, method: str) -> tuple:
        """Calls the provider from the automation client, which holds the control permission."""
        return parse_control_output(self.control_output(method))

    def control_output(self, method: str) -> str:
        return self.device.adb.shell(
            "am broadcast -n %s --es method %s" % (CLIENT_RECEIVER, method), timeout=120
        ).stdout

    def status(self) -> dict:
        return self.control("status")[1]

    def shell_control(self, method: str) -> str:
        """Calls the provider from the shell, which lacks the control permission."""
        result = self.device.adb.shell(
            "content call --uri %s --method %s" % (CONFIG_URI, method), check=False
        )
        return result.stdout + result.stderr

    def prefs(self) -> str:
        return self.device.read_app_file(APP_PACKAGE, PREFS_FILE) or ""
