from __future__ import annotations

import threading

from .config import FORCE_CASUAL_KEY
from .network import probe_retroachievements
from .utils import self_user_agent

START_PROBE_TIMEOUT_SECONDS = 3.0


def with_casual_decision(config_data: dict) -> dict:
    """The config for one proxy start. Hardcore only counts online, so a start
    without a connection to RetroAchievements switches the emulators to casual until
    the proxy stops; otherwise the player's setting stays."""
    return {**config_data, FORCE_CASUAL_KEY: not _can_reach_retroachievements(config_data)}


def _can_reach_retroachievements(config_data: dict) -> bool:
    # Bounded, because an emulator that resumes a game at boot reads its config
    # within seconds.
    reachable = threading.Event()

    def probe() -> None:
        if probe_retroachievements(config_data, user_agent=self_user_agent(), force=True):
            reachable.set()

    probe_thread = threading.Thread(target=probe, name="raproxy-start-probe", daemon=True)
    probe_thread.start()
    probe_thread.join(START_PROBE_TIMEOUT_SECONDS)
    return reachable.is_set()
