"""What patching does to an emulator's hardcore setting.

The captured pre-patch values hold a hardcore key only while the proxy has forced
casual, so its presence means the setting has to be given back."""

from __future__ import annotations

from collections.abc import Iterable

from ..config import is_casual_forced


def hardcore_updates(
    casual_values: dict[str, str], config_data: dict, already_patched: bool, saved: dict | None
) -> dict[str, str | None]:
    """Values to write. An online start leaves the setting alone, except that it
    undoes a casual start that was never stopped, such as one before a reboot."""
    if is_casual_forced(config_data):
        return dict(casual_values)
    if not already_patched or not saved:
        return {}
    return {key: saved[key] for key in casual_values if key in saved}


def merged_previous(saved: dict | None, result: dict, hardcore_keys: Iterable[str]) -> dict:
    """A re-patch would capture the proxy's own values, so the first capture is kept."""
    captured = result.get("previous", {})
    if not result.get("already_patched") or saved is None:
        return captured

    merged = dict(saved)
    for key in hardcore_keys:
        if key in captured:
            merged.setdefault(key, captured[key])
        else:
            merged.pop(key, None)
    return merged
