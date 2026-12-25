"""Host and hardcore patching for emulators that read a custom
RetroAchievements host from one section of their own ini file."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

from ..config import is_casual_forced, proxy_value
from .hardcore_setting import hardcore_updates, merged_previous
from .dolphin_cfg import extract_achievements_value, update_achievements_section
from ..utils import write_emulator_config


@dataclass(frozen=True)
class HostSetting:
    section: str
    host_key: str
    hardcore_key: str
    hardcore_off: str
    previous_state_key: str
    path_state_key: str


def patch(
    setting: HostSetting,
    ini_path: str | None,
    config_data: dict,
    saved: dict | None = None,
) -> dict:
    if ini_path is None:
        return {"exists": False, "changed": False, "path": None, "previous": {}}

    target = Path(ini_path)
    if not target.exists():
        return {"exists": False, "changed": False, "path": str(target), "previous": {}}

    original = target.read_text(encoding="utf-8", errors="replace")
    captured_keys = [setting.host_key]
    if is_casual_forced(config_data):
        captured_keys.append(setting.hardcore_key)
    previous = {
        key: extract_achievements_value(original, key, setting.section) for key in captured_keys
    }
    already_patched = previous[setting.host_key] == proxy_value(config_data)
    transformed = update_achievements_section(
        original,
        {
            setting.host_key: proxy_value(config_data),
            **hardcore_updates(
                {setting.hardcore_key: setting.hardcore_off}, config_data, already_patched, saved
            ),
        },
        setting.section,
    )
    if transformed != original:
        write_emulator_config(target, transformed)

    return {
        "exists": True,
        "changed": transformed != original,
        "already_patched": already_patched,
        "path": str(target),
        "previous": previous,
    }


def store_previous(setting: HostSetting, patch_state: dict, result: dict) -> None:
    patch_state[setting.previous_state_key] = merged_previous(
        patch_state.get(setting.previous_state_key), result, (setting.hardcore_key,)
    )
    patch_state[setting.path_state_key] = result.get("path")


def revert(
    setting: HostSetting, ini_path: str | None, config_data: dict, previous: dict | None
) -> dict:
    if ini_path is None:
        return {"exists": False, "changed": False, "path": None}

    target = Path(ini_path)
    if not target.exists():
        return {"exists": False, "changed": False, "path": str(target)}

    current = target.read_text(encoding="utf-8", errors="replace")
    restored = dict(previous or {})
    if restored.get(setting.host_key) == proxy_value(config_data):
        restored[setting.host_key] = None
    transformed = update_achievements_section(
        current,
        {
            key: restored.get(key)
            for key in (setting.host_key, setting.hardcore_key)
            if key == setting.host_key or key in restored
        },
        setting.section,
    )
    if transformed != current:
        write_emulator_config(target, transformed)
    return {"exists": True, "changed": transformed != current, "path": str(target)}
