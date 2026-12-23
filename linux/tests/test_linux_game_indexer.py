from __future__ import annotations

import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

from linux.raofflineproxy import cache_keys, cache_queue, es_export, game_indexer, rom_browser, storage

USER = "misantronic"


class GameIndexerTestCase(unittest.TestCase):
    def setUp(self) -> None:
        temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(temp_dir.cleanup)
        self.root = Path(temp_dir.name)
        self.database_path = self.root / "test.sqlite3"
        self.ids_file = self.root / "cached_game_ids.txt"
        for target, name, value in (
            (es_export, "CACHED_IDS_FILE", self.ids_file),
            (es_export, "CONFIG_DIR", self.root),
            (game_indexer, "index_lock", cache_queue.FileLock(self.root / "game_index.lock")),
        ):
            patcher = patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)
        self.store = storage.Storage(database_path=self.database_path)
        self.addCleanup(lambda: self.store.close())

    def add_unindexed(self, *game_ids: int) -> None:
        for game_id in game_ids:
            self.store._connection.execute(
                "INSERT INTO api_cache(cacheKey, responseBody, cachedAt, firstCachedAt) VALUES(?, ?, 1, 1)",
                (
                    cache_keys.patch(game_id, USER),
                    f'{{"Success":true,"PatchData":{{"ID":{game_id},"Title":"Game {game_id}","ConsoleID":4}}}}',
                ),
            )
        self.store._connection.commit()

    def listed_ids(self) -> list[int]:
        return sorted(game.game_id for game in rom_browser.list_cached_games(self.store))

    def stop_after(self, entries: int):
        checks = iter(range(entries + 1))
        return lambda: next(checks, None) is None


class IndexMissingGameMetaTests(GameIndexerTestCase):
    def test_opening_the_storage_does_not_index(self) -> None:
        self.add_unindexed(1, 2)
        self.store.close()

        self.store = storage.Storage(database_path=self.database_path)

        self.assertEqual([], self.listed_ids())
        self.assertEqual(0, self.store.count_indexed_game_meta())

    def test_a_stopped_run_keeps_its_entries_and_the_next_one_finishes(self) -> None:
        self.add_unindexed(1, 2, 3)

        self.assertEqual(2, self.store.index_missing_game_meta(self.stop_after(2)))
        self.assertEqual([1, 2], self.listed_ids())

        self.assertEqual(1, self.store.index_missing_game_meta())
        self.assertEqual([1, 2, 3], self.listed_ids())
        self.assertEqual(3, self.store.count_indexed_game_meta())

    def test_an_entry_removed_while_indexing_stays_removed(self) -> None:
        self.add_unindexed(1, 2)
        original = storage.game_meta_row

        def remove_first_then_parse(cache_key: str, response_body: str) -> tuple:
            self.store.delete_cache(cache_keys.patch(1, USER))
            return original(cache_key, response_body)

        with patch.object(storage, "game_meta_row", side_effect=remove_first_then_parse):
            self.store.index_missing_game_meta()

        self.assertEqual([2], self.listed_ids())

    def test_an_entry_written_while_indexing_is_not_overwritten(self) -> None:
        self.add_unindexed(1)
        original = storage.game_meta_row
        newer = '{"Success":true,"PatchData":{"ID":1,"Title":"Newer","ConsoleID":4}}'

        def parse_then_write_newer(cache_key: str, response_body: str) -> tuple:
            row = original(cache_key, response_body)
            with patch.object(storage, "game_meta_row", original):
                self.store.upsert_cache(cache_key, newer)
            return row

        with patch.object(storage, "game_meta_row", side_effect=parse_then_write_newer):
            self.store.index_missing_game_meta()

        self.assertEqual("Newer", rom_browser.find_cached_game(self.store, 1).title)

    def test_a_closed_storage_is_left_alone(self) -> None:
        self.add_unindexed(1)
        self.store.close()

        self.assertEqual(0, self.store.index_missing_game_meta())


class GameIndexerThreadTests(GameIndexerTestCase):
    def test_indexes_and_exports_the_game_ids(self) -> None:
        self.add_unindexed(1, 2)

        indexer = game_indexer.GameIndexer(self.store)
        indexer.start()
        indexer.join(10)

        self.assertEqual([1, 2], self.listed_ids())
        self.assertEqual("1\n2\n", self.ids_file.read_text())

    def test_waits_while_another_process_indexes(self) -> None:
        self.add_unindexed(1)
        indexer = game_indexer.GameIndexer(self.store)

        with game_indexer.index_lock.hold():
            indexer.start()
            indexer.join(0.2)
            self.assertTrue(indexer.is_alive())
            self.assertEqual([], self.listed_ids())
        indexer.join(10)

        self.assertEqual([1], self.listed_ids())

    def test_stop_ends_the_wait(self) -> None:
        self.add_unindexed(1)
        indexer = game_indexer.GameIndexer(self.store)

        with game_indexer.index_lock.hold():
            indexer.start()
            indexer.stop()
            indexer.join(10)
            self.assertFalse(indexer.is_alive())

        self.assertEqual([], self.listed_ids())


if __name__ == "__main__":
    unittest.main()
