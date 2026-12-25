from __future__ import annotations

import os
from pathlib import Path

from .. import platforms
from ..config import is_casual_forced, proxy_value
from .hardcore_setting import hardcore_updates, merged_previous
from ..utils import detect_emulator_path, write_emulator_config

ACHIEVEMENTS_SECTION = "[Achievements]"
HOST_KEY = "HostUrl"
HARDCORE_KEY = "HardcoreEnabled"


def detect_dolphin_config_dir(config_data: dict) -> str | None:
    return detect_emulator_path(
        config_data,
        "dolphin_config_dir",
        "RAOFFLINEPROXY_DOLPHIN_CONFIG_DIR",
        platforms.current().dolphin_config_dir,
    )


def detect_dolphin_ini(config_data: dict) -> str | None:
    configured = config_data.get("dolphin_ini")
    if configured:
        return str(configured)

    env_override = os.environ.get("RAOFFLINEPROXY_DOLPHIN_INI")
    if env_override:
        return env_override

    config_dir = detect_dolphin_config_dir(config_data)
    if config_dir is None:
        return None

    return str(Path(config_dir) / "RetroAchievements.ini")


def patch_dolphin_ini(config_data: dict, saved: dict | None = None) -> dict:
    ini_path = detect_dolphin_ini(config_data)
    if ini_path is None:
        return {"exists": False, "changed": False, "path": None, "previous": {}}

    target = Path(ini_path)
    if not target.exists():
        return {"exists": False, "changed": False, "path": str(target), "previous": {}}

    original = target.read_text(encoding="utf-8", errors="replace")
    captured_keys = [HOST_KEY]
    if is_casual_forced(config_data):
        captured_keys.append(HARDCORE_KEY)
    previous = {key: extract_achievements_value(original, key) for key in captured_keys}
    already_patched = previous[HOST_KEY] == proxy_value(config_data)
    transformed = build_patched_dolphin_ini(
        original,
        config_data,
        hardcore_updates({HARDCORE_KEY: "False"}, config_data, already_patched, saved),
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


def store_dolphin_previous(patch_state: dict, dolphin: dict) -> None:
    """Record the pre-patch ini values without poisoning them on re-patch.

    Re-running the patch while the ini is already patched would otherwise
    capture the proxy's own values as "previous"; keep the first-captured set.
    """
    patch_state["dolphin_previous"] = merged_previous(
        patch_state.get("dolphin_previous"), dolphin, (HARDCORE_KEY,)
    )
    patch_state["dolphin_ini_path"] = dolphin.get("path")


def revert_dolphin_ini(config_data: dict, previous: dict | None = None) -> dict:
    ini_path = detect_dolphin_ini(config_data)
    if ini_path is None:
        return {"exists": False, "changed": False, "path": None}

    target = Path(ini_path)
    if not target.exists():
        return {"exists": False, "changed": False, "path": str(target)}

    current = target.read_text(encoding="utf-8", errors="replace")
    transformed = build_reverted_dolphin_ini(
        current, _sanitize_previous(config_data, previous or {})
    )
    if transformed != current:
        write_emulator_config(target, transformed)

    return {"exists": True, "changed": transformed != current, "path": str(target)}


def build_patched_dolphin_ini(
    content: str, config_data: dict, hardcore: dict[str, str | None] | None = None
) -> str:
    return update_achievements_section(
        content,
        {
            HOST_KEY: proxy_value(config_data),
            **({HARDCORE_KEY: "False"} if hardcore is None else hardcore),
        },
    )


def _sanitize_previous(config_data: dict, previous: dict) -> dict:
    """Drop a captured host value that is actually the proxy address.

    Re-patching an already-patched ini (e.g. autostart re-running on every
    boot) records the proxy host itself as the "previous" value. Restoring
    that would re-point Dolphin at the dead local proxy, so treat it as unset.
    """
    sanitized = dict(previous)
    if sanitized.get(HOST_KEY) == proxy_value(config_data):
        sanitized[HOST_KEY] = None
    return sanitized


def build_reverted_dolphin_ini(content: str, previous: dict) -> str:
    # Unlike PPSSPP, Dolphin's default ini has no HostUrl key at all until
    # patched, so a captured `None` (never set / sanitized away) means the
    # key should be removed entirely rather than restored as an empty value.
    updates = {HOST_KEY: previous.get(HOST_KEY)}
    if HARDCORE_KEY in previous:
        updates[HARDCORE_KEY] = previous[HARDCORE_KEY] or "False"
    return update_achievements_section(content, updates)


def update_achievements_section(
    content: str, updates: dict[str, str | None], section: str = ACHIEVEMENTS_SECTION
) -> str:
    """Apply key updates within [Achievements] (or another section); a `None`
    value removes the key."""
    lines = content.split("\n")
    section_index = next(
        (i for i, line in enumerate(lines) if line.strip() == section),
        None,
    )

    if section_index is None:
        additions = {key: value for key, value in updates.items() if value is not None}
        if not additions:
            return content
        suffix = "\n".join(f"{key} = {value}" for key, value in additions.items())
        return content.rstrip("\n") + f"\n{section}\n{suffix}\n"

    section_end = next(
        (
            i
            for i in range(section_index + 1, len(lines))
            if lines[i].strip().startswith("[") and lines[i].strip().endswith("]")
        ),
        len(lines),
    )

    remaining = dict(updates)
    result = lines[: section_index + 1]
    for index in range(section_index + 1, section_end):
        stripped = lines[index].strip()
        separator = stripped.find("=")
        if separator == -1:
            result.append(lines[index])
            continue
        key = stripped[:separator].strip()
        if key not in remaining:
            result.append(lines[index])
            continue
        value = remaining.pop(key)
        if value is not None:
            result.append(f"{key} = {value}")
        # value is None: drop this line, removing the key entirely.

    result.extend(f"{key} = {value}" for key, value in remaining.items() if value is not None)
    result.extend(lines[section_end:])

    return "\n".join(result)


def extract_achievements_value(
    content: str, key: str, section: str = ACHIEVEMENTS_SECTION
) -> str | None:
    in_section = False
    for line in content.splitlines():
        stripped = line.strip()
        if stripped.startswith("[") and stripped.endswith("]"):
            in_section = stripped == section
            continue
        if not in_section:
            continue

        separator = stripped.find("=")
        if separator == -1:
            continue
        current_key = stripped[:separator].strip()
        if current_key != key:
            continue
        return stripped[separator + 1 :].strip()

    return None
