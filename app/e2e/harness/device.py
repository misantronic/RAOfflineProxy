from __future__ import annotations

import base64
import re
import shlex
import time

from app.e2e.harness.adb import Adb, AdbError

NOTIFICATION_RECORD = re.compile(r"NotificationRecord\(")
NOTIFICATION_TITLE = re.compile(r"android\.title=\S+ \((.*)\)")
NOTIFICATION_TEXT = re.compile(r"android\.text=\S+ \((.*)\)")
LOGCAT_END = "raop-logcat-end\n"


def _b64(content: str) -> str:
    return base64.b64encode(content.encode("utf-8")).decode("ascii")


class AndroidDevice:
    """Device-level operations over adb; knows nothing about the app under test."""

    def __init__(self, adb: Adb) -> None:
        self.adb = adb
        self.forwards: dict = {}
        adb.on_transport_restored.append(self.restore_forwards)

    def restore_forwards(self) -> None:
        """The adb server drops a device's forwards when its transport reconnects."""
        for local_port, device_port in self.forwards.items():
            self.adb._run_once(("forward", "tcp:%d" % local_port, "tcp:%d" % device_port), 30, None)

    def wait_for_boot(self, timeout: float = 600.0) -> None:
        self.adb.run("wait-for-device", timeout=timeout)
        deadline = time.time() + timeout
        while time.time() < deadline:
            result = self.adb.shell("getprop sys.boot_completed", check=False)
            if result.stdout.strip() == "1":
                return
            time.sleep(2.0)
        raise TimeoutError("device did not finish booting")

    def sdk_int(self) -> int:
        return int(self.adb.shell("getprop ro.build.version.sdk").stdout.strip())

    def disable_animations(self) -> None:
        for key in (
            "window_animation_scale",
            "transition_animation_scale",
            "animator_duration_scale",
        ):
            self.adb.shell("settings put global %s 0" % key)

    def lock_landscape(self) -> None:
        self.adb.shell("settings put system accelerometer_rotation 0")
        self.adb.shell("settings put system user_rotation 1")
        # Android 12+ ignores user_rotation alone; `wm user-rotation` does not exist on 11.
        self.adb.shell("wm user-rotation lock 1", check=False)

    def hide_error_dialogs(self) -> None:
        self.adb.shell("settings put global hide_error_dialogs 1")

    def install(self, apk: str) -> None:
        self.adb.run("install", "-r", "-g", apk, timeout=300)

    def is_installed(self, package: str) -> bool:
        result = self.adb.shell("pm path %s" % package, check=False)
        return result.stdout.strip().startswith("package:")

    def clear_data(self, package: str) -> None:
        self.adb.shell("pm clear %s" % package)

    def force_stop(self, package: str) -> None:
        self.adb.shell("am force-stop %s" % package)

    def grant(self, package: str, permission: str) -> None:
        self.adb.shell("pm grant %s %s" % (package, permission))

    def revoke(self, package: str, permission: str) -> None:
        self.adb.shell("pm revoke %s %s" % (package, permission))

    def set_battery_unrestricted(self, package: str, unrestricted: bool) -> None:
        self.adb.shell("dumpsys deviceidle whitelist %s%s" % ("+" if unrestricted else "-", package))

    def allow_all_files_access(self, package: str) -> None:
        self.adb.shell("appops set %s MANAGE_EXTERNAL_STORAGE allow" % package)

    def launch(self, component: str) -> None:
        self.adb.shell("am start -W -n %s" % component, timeout=60)

    def forward(self, local_port: int, device_port: int) -> None:
        self.adb.run("forward", "tcp:%d" % local_port, "tcp:%d" % device_port)
        self.forwards[local_port] = device_port

    def remove_forward(self, local_port: int) -> None:
        self.forwards.pop(local_port, None)
        self.adb.run("forward", "--remove", "tcp:%d" % local_port, check=False)

    def write_file(self, path: str, content: str) -> None:
        parent = path.rsplit("/", 1)[0]
        self.adb.shell(
            "mkdir -p %s && base64 -d > %s"
            % (shlex.quote(parent), shlex.quote(path)),
            stdin=_b64(content),
        )

    def read_file(self, path: str) -> str | None:
        result = self.adb.shell("cat %s" % shlex.quote(path), check=False)
        return result.stdout if result.returncode == 0 else None

    def exists(self, path: str) -> bool:
        return self.adb.shell("test -e %s" % shlex.quote(path), check=False).returncode == 0

    def remove(self, path: str) -> None:
        self.adb.shell("rm -f %s" % shlex.quote(path), check=False)

    def write_app_file(self, package: str, relative_path: str, content: str) -> None:
        parent = relative_path.rsplit("/", 1)[0] if "/" in relative_path else "."
        self.adb.shell(
            "run-as %s sh -c %s"
            % (
                package,
                shlex.quote(
                    "mkdir -p %s && base64 -d > %s"
                    % (shlex.quote(parent), shlex.quote(relative_path))
                ),
            ),
            stdin=_b64(content),
        )

    def remove_app_file(self, package: str, relative_path: str) -> None:
        self.adb.shell("run-as %s rm -f %s" % (package, shlex.quote(relative_path)), check=False)

    def read_app_file(self, package: str, relative_path: str) -> str | None:
        result = self.adb.shell(
            "run-as %s cat %s" % (package, shlex.quote(relative_path)), check=False
        )
        return result.stdout if result.returncode == 0 else None

    def pull_app_file(self, package: str, relative_path: str) -> bytes | None:
        try:
            return self.adb.output_bytes("exec-out", "run-as", package, "cat", relative_path)
        except AdbError:
            return None

    def input_text(self, text: str) -> None:
        self.adb.shell("input text %s" % shlex.quote(text))

    def press(self, keycode: str) -> None:
        self.adb.shell("input keyevent %s" % keycode)

    def keyboard_shown(self) -> bool:
        # Filtered on the device: the keyboard's whole dump is large and slow on an emulator.
        result = self.adb.shell("dumpsys input_method | grep -c mInputShown=true", check=False)
        return result.stdout.strip() not in ("", "0")

    def hide_keyboard(self) -> None:
        """BACK closes the soft keyboard but would cancel a dialog once it is gone."""
        if self.keyboard_shown():
            self.press("KEYCODE_BACK")
            time.sleep(1.0)

    def set_airplane_mode(self, enabled: bool) -> None:
        self.adb.shell(
            "cmd connectivity airplane-mode %s" % ("enable" if enabled else "disable")
        )

    def deny_all_files_access(self, package: str) -> None:
        self.adb.shell("appops set %s MANAGE_EXTERNAL_STORAGE deny" % package)

    def reconnect_wifi(self) -> None:
        self.adb.shell("svc wifi enable", check=False)
        self.adb.shell("cmd wifi connect-network AndroidWifi open", check=False)

    def wifi_has_address(self) -> bool:
        return "inet " in self.adb.shell("ip -4 addr show wlan0", check=False).stdout

    def wait_for_wifi(self, timeout: float = 120.0, retry_after: float = 20.0) -> None:
        """Wireless debugging needs a Wi-Fi network with an address. A loaded emulator drops its
        Wi-Fi when the gateway answers too late, and reconnecting takes a while, so the attempts
        are spaced out instead of restarting the connection that is still being set up."""
        deadline = time.time() + timeout
        next_attempt = 0.0
        while time.time() < deadline:
            if self.wifi_has_address():
                return
            if time.time() >= next_attempt:
                self.reconnect_wifi()
                next_attempt = time.time() + retry_after
            time.sleep(2.0)
        raise TimeoutError("Wi-Fi did not get an address within %.0fs" % timeout)

    def enable_developer_options(self, timeout: float = 60.0) -> None:
        """The setting alone is not enough: some images keep a "disabled" page until a Settings screen opens."""
        self.adb.shell("settings put global development_settings_enabled 1")
        self.adb.shell("am start -W -a android.settings.DATE_SETTINGS", timeout=60)
        deadline = time.time() + timeout
        while time.time() < deadline:
            resolved = self.adb.shell(
                "cmd package resolve-activity --brief -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
            ).stdout
            if "DevelopmentSettingsDisabledActivity" not in resolved:
                self.force_stop("com.android.settings")
                return
            time.sleep(1.0)
        raise TimeoutError("Developer options stayed locked: %s" % resolved.strip())

    def set_wireless_debugging(self, enabled: bool) -> None:
        self.adb.shell("settings put global adb_wifi_enabled %d" % int(enabled))

    def wireless_debugging_enabled(self) -> bool:
        return self.adb.shell("settings get global adb_wifi_enabled").stdout.strip() == "1"

    def clear_logcat(self) -> None:
        self.adb.run("logcat", "-c", check=False)

    def logcat(self, attempts: int = 5) -> str:
        """Wireless debugging can drop the connection halfway through, so the log only counts once
        its end marker arrived. A cut-off log would look like the app never logged the rest."""
        command = "logcat -d -b main,system,crash && echo %s" % LOGCAT_END.strip()
        for _ in range(attempts):
            log = self.adb.shell(command, check=False, timeout=60).stdout
            if log.endswith(LOGCAT_END):
                return log.removesuffix(LOGCAT_END)
            time.sleep(2.0)
        raise AdbError("logcat was cut off %d times in a row" % attempts)

    def screenshot(self) -> bytes:
        return self.adb.output_bytes("exec-out", "screencap", "-p")

    def foreground(self) -> str:
        result = self.adb.shell("dumpsys activity activities", check=False)
        return "\n".join(
            line.strip()
            for line in result.stdout.splitlines()
            if "ResumedActivity" in line or "mFocusedApp" in line
        )

    def service_running(self, package: str, service_class: str) -> bool:
        result = self.adb.shell("dumpsys activity services %s" % package, check=False)
        return service_class in result.stdout

    def notification_dump(self) -> str:
        return self.adb.shell("dumpsys notification --noredact", check=False, timeout=60).stdout

    def notification(self, package: str, notification_id: int) -> tuple | None:
        """(title, text) of one posted notification, or None when absent."""
        return find_notification(self.notification_dump(), package, notification_id)


def find_notification(dump: str, package: str, notification_id: int) -> tuple | None:
    for record in NOTIFICATION_RECORD.split(dump)[1:]:
        header = record.split("\n", 1)[0]
        if "pkg=%s " % package not in header or " id=%d " % notification_id not in header:
            continue
        title = NOTIFICATION_TITLE.search(record)
        text = NOTIFICATION_TEXT.search(record)
        return (
            title.group(1) if title else None,
            text.group(1) if text else None,
        )
    return None
