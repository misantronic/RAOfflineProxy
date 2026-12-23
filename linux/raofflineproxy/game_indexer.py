from __future__ import annotations

import logging
import threading

from . import es_export
from .cache_queue import FileLock
from .config import CONFIG_DIR
from .image_cache import lower_thread_priority
from .storage import Storage

LOGGER = logging.getLogger("raofflineproxy")
INDEX_LOCK_FILE = CONFIG_DIR / "game_index.lock"

index_lock = FileLock(INDEX_LOCK_FILE)


class GameIndexer(threading.Thread):
    """Indexes the cached games beside the menu and the proxy service. One of them does it at a
    time: the other waits, then takes over what is left if the first one was closed."""

    def __init__(self, storage: Storage) -> None:
        super().__init__(daemon=True)
        self.storage = storage
        self.stop_event = threading.Event()

    def stop(self) -> None:
        self.stop_event.set()

    def run(self) -> None:
        lower_thread_priority()
        try:
            with index_lock.hold(should_abort=self.stop_event.is_set) as held:
                if not held:
                    return
                indexed = self.storage.index_missing_game_meta(self.stop_event.is_set)
                if indexed and not self.stop_event.is_set():
                    es_export.export_cached_game_ids(self.storage)
        except Exception:
            LOGGER.exception("Indexing cached games failed")
