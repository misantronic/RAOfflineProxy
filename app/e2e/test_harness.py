from __future__ import annotations

import json
import subprocess
import urllib.request

import pytest

from app.e2e.harness.adb import Adb, AdbError
from app.e2e.harness.device import AndroidDevice
from app.e2e.harness.diagnostics import artifact_dir, capture
from app.e2e.harness.fake_ra_host import HostFakeRa
from app.e2e.harness.session import PROXY_VALUE, cfg_value, parse_control_output, retroarch_cfg
from app.e2e.harness.ui import Ui

NOTIFICATION_DUMP = """\
Current Notification Manager state:
  Notification List:
    NotificationRecord(0x0a1b2c3d: pkg=com.other.app user=UserHandle{0} id=1 tag=null importance=3 key=0|com.other.app|1|null|10150: Notification(channel=x))
      extras={
        android.title=String (Other title)
        android.text=String (Other text)
      }
    NotificationRecord(0x0f0e0d0c: pkg=com.raofflineproxy user=UserHandle{0} id=1 tag=null importance=2 key=0|com.raofflineproxy|1|null|10151: Notification(channel=proxy_service))
      extras={
        android.title=String (Offline)
        android.text=String (Idle · 1 pending award)
      }
"""

UI_DUMP = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="" resource-id="com.raofflineproxy:id/drawer_layout" enabled="true" bounds="[0,0][1080,2400]">
    <node index="1" text="START PROXY" resource-id="com.raofflineproxy:id/btn_start_proxy" enabled="false" bounds="[100,1200][980,1340]" />
  </node>
</hierarchy>
"""


class FakeAdb:
    def __init__(self, outputs: dict) -> None:
        self.outputs = outputs
        self.commands: list = []
        self.on_transport_restored: list = []

    def shell(self, command: str, check: bool = True, timeout: float = 120, stdin=None):
        self.commands.append(command)
        stdout = next(
            (output for prefix, output in self.outputs.items() if command.startswith(prefix)),
            "",
        )
        return subprocess.CompletedProcess(command, 0, stdout=stdout, stderr="")


def test_cfg_value_reads_quoted_values():
    content = retroarch_cfg(hardcore=True, custom_host=PROXY_VALUE)
    assert cfg_value(content, "cheevos_hardcore_mode_enable") == "true"
    assert cfg_value(content, "cheevos_custom_host") == PROXY_VALUE
    assert cfg_value(content, "missing_key") is None


def test_control_output_yields_result_and_status():
    output = (
        'Broadcasting: Intent { flg=0x400000 cmp=com.raofflineproxy.e2e.client/.ControlReceiver (has extras) }\n'
        'Broadcast completed: result=0, data="start -> result=ok status={"version":1,"running":true,'
        '"queue":{"count":0,"state":"idle","nextWindowAt":null}}"\n'
    )
    result, status = parse_control_output(output)
    assert result == "ok"
    assert status["running"] is True
    assert status["queue"]["nextWindowAt"] is None


def test_control_output_without_result_is_none():
    output = 'Broadcast completed: result=0, data="status -> result=null status={"version":1}"\n'
    assert parse_control_output(output) == (None, {"version": 1})


def test_control_output_rejects_errors():
    output = 'Broadcast completed: result=0, data="stop -> error=SecurityException: denied"\n'
    with pytest.raises(AssertionError):
        parse_control_output(output)


def test_notification_is_matched_by_package_and_id():
    device = AndroidDevice(FakeAdb({"dumpsys notification": NOTIFICATION_DUMP}))
    assert device.notification("com.raofflineproxy", 1) == ("Offline", "Idle · 1 pending award")
    assert device.notification("com.raofflineproxy", 2) is None


def test_lock_landscape_disables_auto_rotate_and_rotates_once():
    adb = FakeAdb({})
    AndroidDevice(adb).lock_landscape()
    assert adb.commands == [
        "settings put system accelerometer_rotation 0",
        "settings put system user_rotation 1",
        "wm user-rotation lock 1",
    ]


def test_ui_finds_views_and_taps_their_centre():
    adb = FakeAdb({"uiautomator dump": "UI hierchary dumped to: /sdcard/x.xml", "cat ": UI_DUMP})
    ui = Ui(adb, "com.raofflineproxy")

    node = ui.find("btn_start_proxy", text="Start proxy")
    assert node is not None and node["enabled"] == "false"
    assert ui.find("btn_start_proxy", text="START PROXY") == node
    assert ui.find("btn_start_proxy", text="Stop proxy") is None

    ui.tap(node)
    assert adb.commands[-1] == "input tap 540 1270"


ANR_DUMP = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="1">
  <node index="0" text="Pixel Launcher isn't responding" resource-id="android:id/alertTitle" bounds="[133,1068][947,1131]" />
  <node index="1" text="Wait" resource-id="android:id/aerr_wait" bounds="[70,1296][1010,1422]" />
</hierarchy>
"""


class ScrollingListAdb(FakeAdb):
    """Shows a settings row below the list's bottom edge until the list is scrolled."""

    def __init__(self) -> None:
        super().__init__({})

    def shell(self, command: str, check: bool = True, timeout: float = 120, stdin=None):
        scrolled = any(done.startswith("input swipe") for done in self.commands)
        row = "[191,781][654,852]" if scrolled else "[191,1051][654,1017]"
        self.outputs = {
            "cat": '<hierarchy rotation="1"><node bounds="[0,0][2400,1080]">'
            '<node text="Wireless debugging" bounds="%s" /></node></hierarchy>' % row
        }
        return super().shell(command, check, timeout, stdin)


def test_ui_scrolls_a_row_below_the_list_into_view_before_it_is_tapped(monkeypatch):
    monkeypatch.setattr("app.e2e.harness.ui.time.sleep", lambda _seconds: None)
    adb = ScrollingListAdb()
    ui = Ui(adb, "com.raofflineproxy")

    ui.tap(ui.wait_until_still("text", "Wireless debugging"))

    inputs = [command for command in adb.commands if command.startswith("input")]
    assert inputs == ["input swipe 1200 810 1200 540 1000", "input tap 422 816"]


def test_ui_dismisses_an_anr_dialog_with_wait():
    adb = FakeAdb({"uiautomator dump": "UI hierchary dumped to: /sdcard/x.xml", "cat ": ANR_DUMP})
    ui = Ui(adb, "com.raofflineproxy")

    assert ui.find("tv_proxy_label", text="Start proxy") is None
    assert adb.commands[-1] == "input tap 540 1359"


def test_ui_reports_display_rotation():
    landscape = UI_DUMP.replace('rotation="0"', 'rotation="1"')
    adb = FakeAdb({"uiautomator dump": "UI hierchary dumped to: /sdcard/x.xml", "cat ": landscape})
    assert Ui(adb, "com.raofflineproxy").rotation() == "1"


def test_ui_treats_a_busy_window_as_not_found():
    adb = FakeAdb({"uiautomator dump": "ERROR: could not get idle state."})
    assert Ui(adb, "com.raofflineproxy").find("btn_start_proxy") is None


@pytest.fixture
def fake_ra():
    server = HostFakeRa("127.0.0.1", 0)
    server.start()
    try:
        yield server
    finally:
        server.stop()


def _gameid(server: HostFakeRa, rom_hash: str) -> dict:
    port = server._ra_server.server_address[1]
    request = urllib.request.Request(
        "http://127.0.0.1:%d/dorequest.php" % port,
        data=("r=gameid&m=%s" % rom_hash).encode("utf-8"),
        headers={"User-Agent": "RetroArch/1.21.0 (Android 14)"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=10) as response:
        return json.loads(response.read().decode("utf-8"))


def test_host_fake_ra_serves_and_resets(fake_ra):
    assert _gameid(fake_ra, "b43c8b4ec999588c04dad79bb8bcc745")["GameID"] == 1447
    assert fake_ra.actions() == ["gameid"]

    fake_ra.reset()

    assert fake_ra.actions() == []
    assert _gameid(fake_ra, "d" * 32)["GameID"] == 0


class FakeDevice:
    def notification_dump(self) -> str:
        return "NotificationRecord(0x1: pkg=com.raofflineproxy id=1)"

    def screenshot(self) -> bytes:
        return b"\x89PNG"

    def foreground(self) -> str:
        return "mResumedActivity: com.raofflineproxy/.ui.MainActivity"

    def logcat(self) -> str:
        raise RuntimeError("adb went away")


def test_diagnostics_capture_survives_a_failing_step(tmp_path):
    adb = FakeAdb({"uiautomator dump": "UI hierchary dumped to: /sdcard/x.xml", "cat ": UI_DUMP})
    target = artifact_dir(tmp_path, "app/e2e/scenarios/test_x.py::TestA::test_b")

    capture(FakeDevice(), Ui(adb, "com.raofflineproxy"), target)

    assert target.name == "app_e2e_scenarios_test_x.py_TestA_test_b"
    assert (target / "screenshot.png").read_bytes() == b"\x89PNG"
    assert "btn_start_proxy" in (target / "window.xml").read_text()
    assert "MainActivity" in (target / "foreground.txt").read_text()
    assert "adb went away" in (target / "logcat.txt").read_text()
    assert "pkg=com.raofflineproxy" in (target / "notifications.txt").read_text()


def _login_database(directory, rows) -> None:
    import sqlite3

    connection = sqlite3.connect(str(directory / "raofflineproxy.db"))
    connection.execute("CREATE TABLE api_cache (cacheKey TEXT PRIMARY KEY, responseBody TEXT)")
    connection.executemany("INSERT INTO api_cache VALUES (?, ?)", rows)
    connection.commit()
    connection.close()


def test_cached_login_is_read_from_the_login_row(tmp_path):
    from app.e2e.harness.session import read_cached_login

    _login_database(
        tmp_path,
        [
            ("patch:1:testuser", "{}"),
            ("login2::testuser", '{"Success":true,"User":"testuser","Token":"tok"}'),
        ],
    )

    assert read_cached_login(tmp_path) == {"user": "testuser", "token": "tok"}


def test_cached_login_is_none_without_a_login_row(tmp_path):
    from app.e2e.harness.session import read_cached_login

    _login_database(tmp_path, [("patch:1:testuser", "{}")])

    assert read_cached_login(tmp_path) is None


def test_cached_login_is_none_without_a_database(tmp_path):
    from app.e2e.harness.session import read_cached_login

    assert read_cached_login(tmp_path) is None


class ScriptedAdb(Adb):
    """An adb client whose device answers from a script instead of a real transport."""

    def __init__(self, answers: list) -> None:
        super().__init__("adb", "emulator-5554")
        self.answers = list(answers)
        self.calls: list = []

    def _run_once(self, args, timeout, stdin):
        self.calls.append(args)
        returncode, stdout, stderr = self.answers.pop(0)
        return subprocess.CompletedProcess(args, returncode, stdout=stdout, stderr=stderr)


def test_adb_repeats_a_command_that_never_reached_a_dropped_transport(monkeypatch):
    monkeypatch.setattr("app.e2e.harness.adb.time.sleep", lambda _seconds: None)
    adb = ScriptedAdb(
        [
            (1, "", "adb: device offline\n"),
            (1, "", "adb: device offline\n"),
            (0, "ready\n", ""),
            (0, "", ""),
        ]
    )
    restored = []
    adb.on_transport_restored.append(lambda: restored.append(True))

    result = adb.shell("input keyevent KEYCODE_BACK")

    assert result.returncode == 0
    assert restored == [True]
    assert adb.calls[-1] == ("shell", "input keyevent KEYCODE_BACK")


def test_adb_does_not_repeat_a_command_that_ran_and_failed():
    adb = ScriptedAdb([(1, "", "cat: /nope: No such file or directory\n")])

    with pytest.raises(AdbError):
        adb.shell("cat /nope")

    assert len(adb.calls) == 1


def test_forwards_are_added_again_once_the_transport_is_back():
    adb = ScriptedAdb([(0, "", ""), (0, "", "")])
    device = AndroidDevice(adb)
    device.forward(18080, 8080)

    adb.on_transport_restored[0]()

    assert adb.calls == [("forward", "tcp:18080", "tcp:8080")] * 2


def test_logcat_is_read_again_when_the_connection_drops_halfway(monkeypatch):
    monkeypatch.setattr("app.e2e.harness.device.time.sleep", lambda _seconds: None)
    adb = ScriptedAdb(
        [
            (255, "I first line\nI cut o", ""),
            (0, "I first line\nI pair result=true\nraop-logcat-end\n", ""),
        ]
    )

    assert AndroidDevice(adb).logcat() == "I first line\nI pair result=true\n"


def test_logcat_never_returns_a_log_that_stays_cut_off(monkeypatch):
    monkeypatch.setattr("app.e2e.harness.device.time.sleep", lambda _seconds: None)
    adb = ScriptedAdb([(255, "I cut o", "")] * 5)

    with pytest.raises(AdbError):
        AndroidDevice(adb).logcat()
