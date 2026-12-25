from __future__ import annotations

import json
import threading

from .flusher import compute_validation_hash
from .utils import (
    extract_action,
    extract_form_param,
    extract_request_param,
    replace_or_append_form_param,
)


class SessionOrigins:
    """Remembers whether RetroAchievements itself started each game session. Only
    those sessions may earn hardcore; one that is unknown, for example after a
    proxy restart, counts as started offline."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._live_by_game_hash: dict[str, bool] = {}
        self._latest_is_live = False

    def record(self, game_hash: str | None, live: bool) -> None:
        with self._lock:
            if game_hash:
                self._live_by_game_hash[game_hash.lower()] = live
            self._latest_is_live = live

    def is_live(self, game_hash: str | None) -> bool:
        # Swapping discs changes the hash without a new session, so an unknown hash
        # follows the latest one.
        with self._lock:
            return self._live_by_game_hash.get((game_hash or "").lower(), self._latest_is_live)


def request_game_hash(path: str, body: str) -> str | None:
    action = extract_action(path, body)
    if action == "ping":
        return extract_request_param(path, body, "x")
    if action == "postactivity":
        return None
    return extract_request_param(path, body, "m")


def casual_request(path: str, body: str) -> tuple[str, str]:
    """The same request in casual mode, with the validation hash recomputed to match."""
    casual = _replace_param(path, body, "h", "0")
    achievement_id = _to_int(extract_request_param(path, body, "a"))
    user = extract_request_param(path, body, "u")
    if achievement_id is None or not user:
        return casual

    offset_seconds = _to_int(extract_request_param(path, body, "o")) or 0
    return _replace_param(
        *casual, "v", compute_validation_hash(achievement_id, user, 0, offset_seconds)
    )


def with_hardcore_unlocks(start_session_body: str) -> str:
    """A session served offline is recorded as casual, so everything already
    unlocked counts as done in hardcore too. Otherwise the emulator would trigger
    all of it again."""
    payload = json.loads(start_session_body)
    payload["HardcoreUnlocks"] = payload.get("Unlocks") or []
    return json.dumps(payload, separators=(",", ":"))


def _replace_param(path: str, body: str, name: str, value: str) -> tuple[str, str]:
    base, separator, query = path.partition("?")
    if separator and extract_form_param(query, name) is not None:
        return f"{base}?{replace_or_append_form_param(query, name, value)}", body
    if extract_form_param(body, name) is not None:
        return path, replace_or_append_form_param(body, name, value)
    return path, body


def _to_int(value: str | None) -> int | None:
    try:
        return int(value or "")
    except ValueError:
        return None
