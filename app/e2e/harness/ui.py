from __future__ import annotations

import re
import time
import xml.etree.ElementTree as ET

from app.e2e.harness.adb import Adb

DUMP_PATH = "/sdcard/raop_window_dump.xml"
ANR_WAIT_BUTTON = "android:id/aerr_wait"
LANDSCAPE = "1"
BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


class UiNotFound(AssertionError):
    pass


class Ui:
    """Finds views by resource id in a uiautomator dump and taps them.

    Deliberately thin: the app is driven the way a user drives it, so the
    start/stop path under test is the real MainViewModel one.
    """

    def __init__(self, adb: Adb, package: str) -> None:
        self.adb = adb
        self.package = package
        self.last_dump_output = ""

    def _qualified(self, resource_id: str) -> str:
        return resource_id if ":" in resource_id else "%s:id/%s" % (self.package, resource_id)

    def dump_xml(self) -> str | None:
        # uiautomator refuses to dump while the window is not idle; the caller retries.
        self.adb.shell("rm -f %s" % DUMP_PATH, check=False)
        result = self.adb.shell("uiautomator dump %s" % DUMP_PATH, check=False, timeout=60)
        self.last_dump_output = (result.stdout + result.stderr).strip()
        xml = self.adb.shell("cat %s" % DUMP_PATH, check=False)
        return xml.stdout if xml.returncode == 0 and xml.stdout.strip() else None

    def dump(self) -> ET.Element | None:
        xml = self.dump_xml()
        if xml is None:
            return None
        try:
            root = ET.fromstring(xml)
        except ET.ParseError:
            return None
        return None if self._dismissed_anr_dialog(root) else root

    def _dismissed_anr_dialog(self, root: ET.Element) -> bool:
        # A slow emulator can raise "<app> isn't responding" for the launcher
        # and it covers the app under test; "Wait" dismisses it harmlessly.
        wait = next(
            (node for node in root.iter("node") if node.get("resource-id") == ANR_WAIT_BUTTON),
            None,
        )
        if wait is None:
            return False
        self.tap(dict(wait.attrib))
        return True

    def rotation(self) -> str | None:
        root = self.dump()
        return None if root is None else root.get("rotation")

    def wait_for_landscape(self, timeout: float = 30.0) -> None:
        deadline = time.time() + timeout
        last = None
        while time.time() < deadline:
            last = self.rotation()
            if last == LANDSCAPE:
                return
            time.sleep(1.0)
        raise UiNotFound("display never rotated to landscape; last rotation: %r" % last)

    def find(self, resource_id: str, text: str | None = None) -> dict | None:
        root = self.dump()
        if root is None:
            return None
        qualified = self._qualified(resource_id)
        for node in root.iter("node"):
            if node.get("resource-id") != qualified:
                continue
            if text is not None and (node.get("text") or "").casefold() != text.casefold():
                continue
            return dict(node.attrib)
        return None

    def wait_for_attribute(self, name: str, value: str, timeout: float = 60.0) -> dict:
        """For views that have no resource id, like drawer entries and system settings rows."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            root = self.dump()
            for node in [] if root is None else root.iter("node"):
                if (node.get(name) or "").casefold() == value.casefold():
                    return dict(node.attrib)
            time.sleep(1.0)
        raise UiNotFound("view with %s=%r not found" % (name, value))

    def scroll_to_text(self, text: str, swipes: int = 25) -> dict:
        for _ in range(swipes):
            try:
                self.wait_for_attribute("text", text, timeout=3)
                break
            except UiNotFound:
                self.swipe_up()
        return self.wait_until_still("text", text)

    def wait_until_still(self, name: str, value: str, timeout: float = 30.0) -> dict:
        """Settings scrolls to a highlighted row late; a tap on the old spot can switch USB debugging off."""
        deadline = time.time() + timeout
        node = self.wait_for_attribute(name, value, timeout=5)
        while time.time() < deadline:
            time.sleep(2.0)
            again = self.wait_for_attribute(name, value, timeout=5)
            if again.get("bounds") == node.get("bounds"):
                if not self._is_clipped(again):
                    return again
                self._swipe(3 / 4, 1 / 2)
            node = again
        raise UiNotFound("view with %s=%r never stopped moving on screen" % (name, value))

    @staticmethod
    def _is_clipped(node: dict) -> bool:
        """A row just below its list is dumped with its bottom above its top. A tap on it would
        land on the navigation bar."""
        match = BOUNDS.match(node.get("bounds", ""))
        if match is None:
            return False
        _left, top, _right, bottom = (int(value) for value in match.groups())
        return bottom <= top

    def swipe_up(self) -> None:
        self._swipe(5 / 6, 1 / 5)

    def _swipe(self, start: float, end: float) -> None:
        """Drags the middle of the screen between two heights, given as fractions from the top."""
        root = self.dump()
        bounds = None if root is None else BOUNDS.match(root[0].get("bounds", ""))
        if bounds is None:
            return
        _left, _top, right, bottom = (int(value) for value in bounds.groups())
        self.adb.shell(
            "input swipe %d %d %d %d 1000" % (right // 2, bottom * start, right // 2, bottom * end)
        )

    def scroll_to(self, resource_id: str, swipes: int = 8) -> dict:
        for _ in range(swipes):
            node = self.find(resource_id)
            if node is not None:
                return node
            self.swipe_up()
        return self.wait_for(resource_id, timeout=5)

    def wait_for(
        self,
        resource_id: str,
        text: str | None = None,
        enabled: bool | None = None,
        timeout: float = 60.0,
    ) -> dict:
        deadline = time.time() + timeout
        last = None
        while time.time() < deadline:
            last = self.find(resource_id, text)
            if last is not None and (enabled is None or (last.get("enabled") == "true") is enabled):
                return last
            time.sleep(1.0)
        raise UiNotFound(
            "view %s (text=%r enabled=%r) not found; last seen: %r; last uiautomator output: %r"
            % (resource_id, text, enabled, last, self.last_dump_output)
        )

    def is_absent(self, resource_id: str, text: str | None = None) -> bool:
        """True only when a dump succeeded and the view is not in it."""
        root = self.dump()
        if root is None:
            return False
        qualified = self._qualified(resource_id)
        return not any(
            node.get("resource-id") == qualified
            and (text is None or (node.get("text") or "").casefold() == text.casefold())
            for node in root.iter("node")
        )

    def wait_gone(self, resource_id: str, text: str | None = None, timeout: float = 30.0) -> None:
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.is_absent(resource_id, text):
                return
            time.sleep(1.0)
        raise UiNotFound("view %s (text=%r) is still showing" % (resource_id, text))

    def tap(self, node: dict) -> None:
        match = BOUNDS.match(node.get("bounds", ""))
        if match is None:
            raise UiNotFound("view has no bounds: %r" % node)
        left, top, right, bottom = (int(value) for value in match.groups())
        self.adb.shell("input tap %d %d" % ((left + right) // 2, (top + bottom) // 2))
