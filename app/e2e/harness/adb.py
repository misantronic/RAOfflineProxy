from __future__ import annotations

import os
import re
import shutil
import subprocess
import time


class AdbError(RuntimeError):
    pass


# The adb client prints these before it sends anything to the device, so the command never ran
# and repeating it after the transport is back cannot do it twice.
TRANSPORT_LOST = re.compile(
    r"^(?:adb|error): (?:device offline|device '[^']*' not found|no devices/emulators found)",
    re.MULTILINE,
)
TRANSPORT_RECOVERY_SECONDS = 90.0


def adb_binary() -> str | None:
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(variable)
        if sdk:
            candidate = os.path.join(sdk, "platform-tools", "adb")
            if os.path.exists(candidate):
                return candidate
    return shutil.which("adb")


class Adb:
    def __init__(self, binary: str, serial: str | None = None) -> None:
        self.binary = binary
        self.serial = serial
        self.on_transport_restored: list = []

    def _base(self) -> list:
        return [self.binary] + (["-s", self.serial] if self.serial else [])

    def run(
        self,
        *args: str,
        check: bool = True,
        timeout: float = 120,
        stdin: str | None = None,
    ) -> subprocess.CompletedProcess:
        result = self._run_once(args, timeout, stdin)
        if result.returncode != 0 and self._transport_lost(result):
            self._wait_for_transport()
            result = self._run_once(args, timeout, stdin)
        if check and result.returncode != 0:
            raise AdbError(
                "adb %s failed (%d):\n%s%s"
                % (" ".join(args), result.returncode, result.stdout, result.stderr)
            )
        return result

    def _run_once(self, args: tuple, timeout: float, stdin: str | None) -> subprocess.CompletedProcess:
        stdin_source = {"input": stdin} if stdin is not None else {"stdin": subprocess.DEVNULL}
        return subprocess.run(
            self._base() + list(args),
            capture_output=True,
            text=True,
            timeout=timeout,
            **stdin_source,
        )

    @staticmethod
    def _transport_lost(result: subprocess.CompletedProcess) -> bool:
        return TRANSPORT_LOST.search(result.stderr) is not None

    def _wait_for_transport(self) -> None:
        """The adb server forgets forwards when a device reconnects, so the owners restore theirs."""
        deadline = time.time() + TRANSPORT_RECOVERY_SECONDS
        while time.time() < deadline:
            probe = self._run_once(("shell", "echo ready"), 15, None)
            if probe.returncode == 0 and "ready" in probe.stdout:
                for restore in self.on_transport_restored:
                    restore()
                return
            time.sleep(2.0)
        raise AdbError("adb transport did not come back within %.0fs" % TRANSPORT_RECOVERY_SECONDS)

    def shell(
        self,
        command: str,
        check: bool = True,
        timeout: float = 120,
        stdin: str | None = None,
    ) -> subprocess.CompletedProcess:
        return self.run("shell", command, check=check, timeout=timeout, stdin=stdin)

    def output_bytes(self, *args: str, timeout: float = 120) -> bytes:
        result = subprocess.run(
            self._base() + list(args),
            capture_output=True,
            stdin=subprocess.DEVNULL,
            timeout=timeout,
        )
        if result.returncode != 0:
            raise AdbError("adb %s failed (%d)" % (" ".join(args), result.returncode))
        return result.stdout

    def devices(self) -> list:
        result = self.run("devices", check=False, timeout=30)
        rows = [line.split("\t") for line in result.stdout.splitlines()[1:]]
        return [row[0] for row in rows if len(row) == 2 and row[1] == "device"]
