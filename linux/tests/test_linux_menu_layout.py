import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

from platform_helpers import use_platform

from linux.raofflineproxy import menu_sdl
from linux.raofflineproxy.platforms import knulli as knulli_platform
from linux.raofflineproxy.storage import Storage


class DummyFont:
    def __init__(self, height: int) -> None:
        self._height = height

    def get_height(self) -> int:
        return self._height


class FakePreviewSurface:
    def get_rect(self, **_kwargs):
        return type("Rect", (), {"left": 0, "centery": 0})()


class FakeScreen:
    def blit(self, *_args) -> None:
        pass


class MenuLayoutTests(unittest.TestCase):
    def test_clear_cache_confirm_labels_show_yes_no(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "clear_cache_confirm"

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            ["YES", "NO"],
        )

    def test_ensure_selection_visible_uses_item_list_signature(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cached_games"
        session.cached_games = [type("Game", (), {"title": "Game One", "game_id": 1})()]
        session.selected_index = 3
        session.scroll_offset = 0
        session.height = 480
        session.message = None
        session.item_font = DummyFont(22)

        items = ["Add ROMs", "Watch folders", "Start Smart Cache", "Game One", "Clear cache", "Back"]
        start_y = 100
        gap = 28

        session.ensure_selection_visible(items, start_y, gap)

        self.assertGreaterEqual(session.scroll_offset, 0)

    def test_restore_view_position_restores_selection_and_scroll(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view_positions = {"cached_games": (5, 2)}
        session.selected_index = 0
        session.scroll_offset = 0

        session.restore_view_position("cached_games")

        self.assertEqual(session.selected_index, 5)
        self.assertEqual(session.scroll_offset, 2)

    def test_bottom_hint_points_to_system_login(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.storage = type(
            "Storage",
            (),
            {"load_login_credentials": lambda self, _config=None: None},
        )()

        self.assertEqual(
            menu_sdl.MenuSdlSession.bottom_hint_text(session),
            "Login to RetroAchievements in system settings.",
        )

    def test_bottom_hint_for_clear_cache_confirm(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "clear_cache_confirm"
        session.calibration_confirm_button = menu_sdl.BTN_SOUTH
        session.calibration_cancel_button = menu_sdl.BTN_EAST

        self.assertEqual(
            menu_sdl.MenuSdlSession.bottom_hint_text(session),
            "Press A to confirm. B to cancel.",
        )

    def test_bottom_hint_for_clear_cache_confirm_uses_fixed_face_labels(self) -> None:
        # The hint shows fixed A=confirm / B=cancel face labels regardless of the
        # calibrated physical buttons.
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "clear_cache_confirm"
        session.calibration_confirm_button = menu_sdl.BTN_EAST
        session.calibration_cancel_button = menu_sdl.BTN_SOUTH

        self.assertEqual(
            menu_sdl.MenuSdlSession.bottom_hint_text(session),
            "Press A to confirm. B to cancel.",
        )

    def test_bottom_hint_for_controller_calibration_prompt(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "controller_calibration"
        session.calibration_step = "confirm"

        self.assertEqual(
            menu_sdl.MenuSdlSession.bottom_hint_text(session),
            "Face buttons only. Press A to continue.",
        )

    def test_status_text_for_controller_calibration_confirm_step(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "controller_calibration"
        session.calibration_step = "confirm"

        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=False),
            "Press the button labeled A",
        )

    def test_labels_empty_during_controller_calibration(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "controller_calibration"

        self.assertEqual(menu_sdl.MenuSdlSession.labels(session, running=False), [])

    def test_status_reports_proxy_and_connectivity_when_credentials_exist(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.main_logged_in = True
        session.main_online = True
        session.refresh_main_menu_state = lambda force=False: None

        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=True),
            "PROXY: RUNNING ONLINE",
        )

    def test_status_reports_login_required_when_credentials_missing(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.main_logged_in = False
        session.main_online = False
        session.refresh_main_menu_state = lambda force=False: None

        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=False),
            "PROXY: STOPPED OFFLINE, LOGIN REQUIRED",
        )

    def test_cached_games_status_shows_count_and_queue(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cached_games"
        session.cached_games = [
            type("Game", (), {"title": "One", "game_id": 1})(),
            type("Game", (), {"title": "Two", "game_id": 2})(),
            type("Game", (), {"title": "Three", "game_id": 3})(),
            type("Game", (), {"title": "Four", "game_id": 4})(),
            type("Game", (), {"title": "Five", "game_id": 5})(),
        ]

        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=False),
            "CACHED: 5",
        )
        session.queued_count = 158
        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=True),
            "CACHED: 5 | QUEUED: 158",
        )
        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=False),
            "CACHED: 5 | QUEUED: 158 (PAUSED, PROXY STOPPED)",
        )
        session.queue_status = "NEXT BATCH: 23:05"
        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=True),
            "CACHED: 5 | QUEUED: 158 | NEXT BATCH: 23:05",
        )

    def test_game_actions_status_includes_cached_unlock_count(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "game_actions"
        session.active_game = type("Game", (), {"game_id": 10701, "title": "Tetris"})()
        session.active_game_unlock_game_id = 10701
        session.active_game_unlock_count_cached = 12

        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=False),
            "GAME ID: 10701, UNLOCKS: 12",
        )

    def test_game_actions_labels_include_unlock_titles(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "game_actions"
        session.active_game = type("Game", (), {"game_id": 10701, "title": "Tetris"})()
        session.active_game_unlock_game_id = 10701
        session.active_game_unlock_titles_cached = ["First Steps", "Commander"]

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            ["Remove cache", "First Steps", "Commander", "Back"],
        )

    def test_file_browser_labels_show_add_folder_at_top(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "file_browser"
        session.browser_dir = type("PathLike", (), {"parent": "/root"})()
        session.browser_root = None
        session.browser_entries = [
            type("Entry", (), {"name": "game1.gba", "is_file": lambda self: True})(),
            type("Entry", (), {"name": "Subdir", "is_file": lambda self: False})(),
        ]
        session.browser_has_cacheable_files = lambda: True

        original_resolve_rom_root = menu_sdl.resolve_rom_root
        original_load_config = menu_sdl.load_config
        try:
            menu_sdl.resolve_rom_root = lambda _config: "/roms"
            menu_sdl.load_config = lambda: {}

            self.assertEqual(
                menu_sdl.MenuSdlSession.labels(session, running=False),
                ["Add folder", "..", "game1.gba", "Subdir", "Cancel"],
            )
        finally:
            menu_sdl.resolve_rom_root = original_resolve_rom_root
            menu_sdl.load_config = original_load_config

    def test_root_labels_show_cached_count_and_hide_empty_pending_awards(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.usage_consent_seen = True
        session.cached_games = [
            type("Game", (), {"title": "Tetris", "game_id": 10701})()
        ]
        session.pending_awards = []
        session.storage = object()

        original_load_config = menu_sdl.load_config
        original_autostart_supported = menu_sdl.autostart_supported
        original_online_check = menu_sdl.online_check
        original_is_logged_in = menu_sdl.MenuSdlSession.is_logged_in
        try:
            menu_sdl.load_config = lambda: {}
            menu_sdl.autostart_supported = lambda _config: False
            menu_sdl.online_check = lambda _config: True
            menu_sdl.MenuSdlSession.is_logged_in = lambda self, _config=None: True

            labels = menu_sdl.MenuSdlSession.labels(session, running=False)

            self.assertIn("Cached games (1)", labels)
            self.assertNotIn("Pending awards (0)", labels)
        finally:
            menu_sdl.load_config = original_load_config
            menu_sdl.autostart_supported = original_autostart_supported
            menu_sdl.online_check = original_online_check
            menu_sdl.MenuSdlSession.is_logged_in = original_is_logged_in

    def test_activate_selected_opens_cached_games_with_counter_label(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.selected_index = 1
        session.cached_games = []
        session.pending_awards = []
        session.running = True
        session.storage = object()
        session.view_positions = {"cached_games": (12, 8)}
        session.scroll_offset = 0

        original_current_labels = menu_sdl.MenuSdlSession.current_labels
        original_proxy_running = menu_sdl.MenuSdlSession.proxy_running
        original_save_view_position = menu_sdl.MenuSdlSession.save_view_position
        original_restore_view_position = menu_sdl.MenuSdlSession.restore_view_position
        original_refresh_cached_games = menu_sdl.MenuSdlSession.refresh_cached_games
        original_load_config = menu_sdl.load_config
        try:
            menu_sdl.MenuSdlSession.current_labels = lambda self, running=None: [
                "Start proxy",
                "Cached games (0)",
                "Uninstall",
                "Exit Menu",
            ]
            menu_sdl.MenuSdlSession.proxy_running = lambda self: False
            menu_sdl.MenuSdlSession.save_view_position = lambda self, key: None
            menu_sdl.MenuSdlSession.restore_view_position = lambda self, key: None
            menu_sdl.MenuSdlSession.refresh_cached_games = lambda self: None
            menu_sdl.load_config = lambda: {}

            menu_sdl.MenuSdlSession.activate_selected(session)

            self.assertEqual(session.view, "cached_games")
            self.assertEqual((0, 0), (session.selected_index, session.scroll_offset))
        finally:
            menu_sdl.MenuSdlSession.current_labels = original_current_labels
            menu_sdl.MenuSdlSession.proxy_running = original_proxy_running
            menu_sdl.MenuSdlSession.save_view_position = original_save_view_position
            menu_sdl.MenuSdlSession.restore_view_position = (
                original_restore_view_position
            )
            menu_sdl.MenuSdlSession.refresh_cached_games = original_refresh_cached_games
            menu_sdl.load_config = original_load_config

    def test_activate_cached_games_selected_opens_clear_cache_confirm_on_knulli(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cached_games"
        session.selected_index = 3
        session.cached_games = []
        session.clear_cache_return_view = "cached_games"

        original_current_labels = menu_sdl.MenuSdlSession.current_labels
        original_save_view_position = menu_sdl.MenuSdlSession.save_view_position
        original_reset_selection = menu_sdl.MenuSdlSession.reset_selection
        try:
            menu_sdl.MenuSdlSession.current_labels = lambda self: [
                "Add ROMs",
                "Watch folders",
                "Start Smart Cache",
                "Clear cache",
                "Back",
            ]
            menu_sdl.MenuSdlSession.save_view_position = lambda self, _view: None
            menu_sdl.MenuSdlSession.reset_selection = lambda self: setattr(self, "selected_index", 0)

            menu_sdl.MenuSdlSession.activate_cached_games_selected(session)

            self.assertEqual(session.view, "clear_cache_confirm")
            self.assertEqual(session.selected_index, 0)
        finally:
            menu_sdl.MenuSdlSession.current_labels = original_current_labels
            menu_sdl.MenuSdlSession.save_view_position = original_save_view_position
            menu_sdl.MenuSdlSession.reset_selection = original_reset_selection

    def test_activate_clear_cache_confirm_yes_clears_cache(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "clear_cache_confirm"
        session.selected_index = 0
        session.clear_cache_return_view = "cached_games"
        session.active_game = object()
        session.storage = object()
        session.message = None
        session.view_positions = {}

        original_clear_cached_games = menu_sdl.clear_cached_games
        original_refresh_cached_games = menu_sdl.MenuSdlSession.refresh_cached_games
        try:
            called = {"cleared": False, "refreshed": False}
            menu_sdl.clear_cached_games = lambda _storage: called.__setitem__("cleared", True)
            menu_sdl.MenuSdlSession.refresh_cached_games = lambda self: called.__setitem__("refreshed", True)

            menu_sdl.MenuSdlSession.activate_clear_cache_confirm_selected(session)

            self.assertTrue(called["cleared"])
            self.assertTrue(called["refreshed"])
            self.assertEqual(session.selected_index, 0)
            self.assertEqual(session.view, "cached_games")
            self.assertIsNone(session.active_game)
            self.assertIsNotNone(session.message)
        finally:
            menu_sdl.clear_cached_games = original_clear_cached_games
            menu_sdl.MenuSdlSession.refresh_cached_games = original_refresh_cached_games

    def test_activate_clear_cache_confirm_no_cancels(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "clear_cache_confirm"
        session.selected_index = 1
        session.clear_cache_return_view = "cached_games"

        original_restore_view_position = menu_sdl.MenuSdlSession.restore_view_position
        original_refresh_cached_games = menu_sdl.MenuSdlSession.refresh_cached_games
        try:
            called = {"restored": None, "refreshed": False}
            menu_sdl.MenuSdlSession.restore_view_position = lambda self, view: called.__setitem__("restored", view)
            menu_sdl.MenuSdlSession.refresh_cached_games = lambda self: called.__setitem__("refreshed", True)

            menu_sdl.MenuSdlSession.activate_clear_cache_confirm_selected(session)

            self.assertEqual(session.view, "cached_games")
            self.assertEqual(called["restored"], "cached_games")
            self.assertTrue(called["refreshed"])
        finally:
            menu_sdl.MenuSdlSession.restore_view_position = original_restore_view_position
            menu_sdl.MenuSdlSession.refresh_cached_games = original_refresh_cached_games

    def test_handle_calibration_key_persists_confirm_then_cancel_mapping(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "controller_calibration"
        session.calibration_step = "confirm"
        session.calibration_confirm_button = None
        session.calibration_cancel_button = None
        session.config_data = {}
        session.message = None
        session.refresh_main_menu_state = lambda force=False: setattr(
            session, "refresh_forced", force
        )

        original_save_config = menu_sdl.save_config
        try:
            saved_configs = []
            menu_sdl.save_config = lambda config: saved_configs.append(dict(config))

            self.assertTrue(
                menu_sdl.MenuSdlSession.handle_calibration_key(
                    session, menu_sdl.BTN_EAST
                )
            )
            self.assertEqual(session.calibration_confirm_button, menu_sdl.BTN_EAST)
            self.assertEqual(session.calibration_step, "cancel")

            self.assertTrue(
                menu_sdl.MenuSdlSession.handle_calibration_key(
                    session, menu_sdl.BTN_SOUTH
                )
            )

            self.assertEqual(session.calibration_cancel_button, menu_sdl.BTN_SOUTH)
            self.assertEqual(session.calibration_step, "done")
            self.assertEqual(session.view, "main")
            self.assertEqual(session.refresh_forced, True)
            self.assertEqual(
                saved_configs,
                [
                    {"controller_confirm_button": menu_sdl.BTN_EAST},
                    {
                        "controller_confirm_button": menu_sdl.BTN_EAST,
                        "controller_cancel_button": menu_sdl.BTN_SOUTH,
                    },
                ],
            )
        finally:
            menu_sdl.save_config = original_save_config

    def test_handle_calibration_key_rejects_duplicate_b_button(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "controller_calibration"
        session.calibration_step = "cancel"
        session.calibration_confirm_button = menu_sdl.BTN_SOUTH
        session.calibration_cancel_button = None
        session.config_data = {"controller_confirm_button": menu_sdl.BTN_SOUTH}
        session.message = None

        original_save_config = menu_sdl.save_config
        try:
            saved_configs = []
            menu_sdl.save_config = lambda config: saved_configs.append(dict(config))

            self.assertTrue(
                menu_sdl.MenuSdlSession.handle_calibration_key(
                    session, menu_sdl.BTN_SOUTH
                )
            )

            self.assertIsNone(session.calibration_cancel_button)
            self.assertEqual(session.calibration_step, "cancel")
            self.assertEqual(session.view, "controller_calibration")
            self.assertEqual(saved_configs, [])
            self.assertIsNotNone(session.message)
        finally:
            menu_sdl.save_config = original_save_config

    def test_init_starts_on_calibration_when_mapping_missing(self) -> None:
        surface = object()

        class FakeClock:
            def tick(self, _fps):
                return None

        class FakeFontModule:
            @staticmethod
            def match_font(_name):
                return None

            @staticmethod
            def Font(_path, size):
                class FakeFont:
                    def __init__(self):
                        self.size = size

                    def set_bold(self, _bold):
                        return None

                    def get_height(self):
                        return self.size

                return FakeFont()

        class FakeTimeModule:
            @staticmethod
            def Clock():
                return FakeClock()

        class FakePygame:
            font = FakeFontModule()
            time = FakeTimeModule()

        with (
            patch.object(menu_sdl, "load_config", return_value={}),
            patch.object(menu_sdl, "open_input_devices", return_value=[]),
            patch.object(menu_sdl, "Storage", return_value=object()),
            patch.object(menu_sdl.MenuSdlSession, "refresh_main_menu_state", return_value=None),
            patch.object(menu_sdl.MenuSdlSession, "refresh_cached_games", return_value=None),
        ):
            session = menu_sdl.MenuSdlSession("runner", surface, 640, 480, FakePygame())

        self.assertEqual(session.view, "controller_calibration")
        self.assertEqual(session.calibration_step, "confirm")

    def test_slow_storage_open_keeps_handling_window_events(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        release = threading.Event()
        opened = object()
        polls: list[object] = []

        def slow_storage():
            self.assertTrue(release.wait(10))
            return opened

        class FakeEvent:
            @staticmethod
            def get(exclude=None):
                polls.append(exclude)
                if len(polls) == 3:
                    release.set()
                return []

        session.pygame = type("FakePygame", (), {"QUIT": 256, "event": FakeEvent})()

        with (
            patch.object(menu_sdl, "Storage", side_effect=slow_storage),
            patch.object(menu_sdl, "STORAGE_NOTICE_DELAY_SECONDS", 0),
            patch.object(session, "render_storage_notice") as notice,
        ):
            self.assertIs(session.open_storage(), opened)

        notice.assert_called_once_with()
        self.assertGreaterEqual(len(polls), 3)
        self.assertEqual(set(polls), {256})

    def test_storage_open_error_reaches_the_caller(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)

        with patch.object(menu_sdl, "Storage", side_effect=OSError("disk")):
            with self.assertRaisesRegex(OSError, "disk"):
                session.open_storage()

    def test_init_skips_calibration_when_mapping_exists(self) -> None:
        surface = object()

        class FakeClock:
            def tick(self, _fps):
                return None

        class FakeFontModule:
            @staticmethod
            def match_font(_name):
                return None

            @staticmethod
            def Font(_path, size):
                class FakeFont:
                    def __init__(self):
                        self.size = size

                    def set_bold(self, _bold):
                        return None

                    def get_height(self):
                        return self.size

                return FakeFont()

        class FakeTimeModule:
            @staticmethod
            def Clock():
                return FakeClock()

        class FakePygame:
            font = FakeFontModule()
            time = FakeTimeModule()

        with (
            patch.object(
                menu_sdl,
                "load_config",
                return_value={
                    "controller_confirm_button": menu_sdl.BTN_EAST,
                    "controller_cancel_button": menu_sdl.BTN_SOUTH,
                },
            ),
            patch.object(menu_sdl, "open_input_devices", return_value=[]),
            patch.object(menu_sdl, "Storage", return_value=object()),
            patch.object(menu_sdl.MenuSdlSession, "refresh_main_menu_state", return_value=None),
            patch.object(menu_sdl.MenuSdlSession, "refresh_cached_games", return_value=None),
        ):
            session = menu_sdl.MenuSdlSession("runner", surface, 640, 480, FakePygame())

        self.assertEqual(session.view, "main")
        self.assertEqual(session.calibration_step, "done")

    def test_refresh_main_menu_state_checks_update_only_on_force(self) -> None:
        use_platform(self, knulli_platform.PLATFORM)
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.usage_consent_seen = True
        session.main_state_refreshed_at = 0.0
        session.main_update_available = False
        session.main_update_version = None
        session.main_update_asset_url = None
        session.main_update_dialog_seen = False

        update_calls = []

        with (
            patch.object(menu_sdl, "load_config", return_value={}),
            patch.object(
                menu_sdl.MenuSdlSession,
                "read_proxy_running",
                return_value=False,
            ),
            patch.object(menu_sdl, "online_check", return_value=True),
            patch.object(
                menu_sdl.MenuSdlSession,
                "is_logged_in",
                return_value=True,
            ),
            patch.object(menu_sdl, "autostart_supported", return_value=False),
            patch.object(menu_sdl, "is_autostart_enabled", return_value=False),
            patch.object(
                menu_sdl,
                "update_status",
                side_effect=lambda platform: update_calls.append(platform)
                or type(
                    "Update",
                    (),
                    {
                        "update_available": False,
                        "latest_version": None,
                        "asset_url": None,
                    },
                )(),
            ),
            patch.object(menu_sdl.time, "monotonic", side_effect=[100.0, 101.5]),
        ):
            menu_sdl.MenuSdlSession.refresh_main_menu_state(session, force=True)
            menu_sdl.MenuSdlSession.refresh_main_menu_state(session, force=False)

        self.assertEqual(update_calls, ["knulli"])

    def test_refresh_main_menu_state_rechecks_update_when_forced_again(self) -> None:
        use_platform(self, knulli_platform.PLATFORM)
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.usage_consent_seen = True
        session.main_state_refreshed_at = 0.0
        session.main_update_available = False
        session.main_update_version = None
        session.main_update_asset_url = None
        session.main_update_dialog_seen = False

        update_calls = []

        with (
            patch.object(menu_sdl, "load_config", return_value={}),
            patch.object(
                menu_sdl.MenuSdlSession,
                "read_proxy_running",
                return_value=False,
            ),
            patch.object(menu_sdl, "online_check", return_value=True),
            patch.object(
                menu_sdl.MenuSdlSession,
                "is_logged_in",
                return_value=True,
            ),
            patch.object(menu_sdl, "autostart_supported", return_value=False),
            patch.object(menu_sdl, "is_autostart_enabled", return_value=False),
            patch.object(
                menu_sdl,
                "update_status",
                side_effect=lambda platform: update_calls.append(platform)
                or type(
                    "Update",
                    (),
                    {
                        "update_available": False,
                        "latest_version": None,
                        "asset_url": None,
                    },
                )(),
            ),
            patch.object(menu_sdl.time, "monotonic", side_effect=[100.0, 101.5]),
        ):
            menu_sdl.MenuSdlSession.refresh_main_menu_state(session, force=True)
            menu_sdl.MenuSdlSession.refresh_main_menu_state(session, force=True)

        self.assertEqual(update_calls, ["knulli", "knulli"])

    def test_storage_corruption_notice_noop_without_incident(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.storage_corruption_notice_seen = False
        session.storage_corruption_active = False

        with patch.object(menu_sdl.storage_corruption, "load_incident", return_value=None):
            menu_sdl.MenuSdlSession.maybe_show_storage_corruption_notice(session)

        self.assertFalse(session.storage_corruption_notice_seen)
        self.assertEqual(session.view, "main")

    def test_storage_corruption_notice_shows_already_reported_incident(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.view_positions = {}
        session.selected_index = 3
        session.scroll_offset = 1
        session.storage_corruption_notice_seen = False
        session.storage_corruption_active = False

        incident = {
            "reported": True,
            "upload_id": "abc123",
            "notified": False,
            "lost_pending_awards": 0,
        }

        with (
            patch.object(menu_sdl.storage_corruption, "load_incident", return_value=incident),
            patch.object(menu_sdl.storage_corruption, "mark_notified") as mark_notified,
        ):
            menu_sdl.MenuSdlSession.maybe_show_storage_corruption_notice(session)

        mark_notified.assert_called_once()
        self.assertTrue(session.storage_corruption_notice_seen)
        self.assertTrue(session.storage_corruption_active)
        self.assertTrue(session.storage_corruption_done)
        self.assertEqual(session.view, "send_logs_progress")
        self.assertEqual(
            session.log_upload_progress_text,
            "A corrupted data file was found and reset.\n"
            "No pending achievements were affected.\n"
            "Support ID: abc123",
        )
        self.assertEqual(session.selected_index, 0)
        self.assertEqual(session.storage_corruption_lost_awards, 0)

    def test_storage_corruption_progress_not_dismissible_while_uploading(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "send_logs_progress"
        session.storage_corruption_active = True
        session.storage_corruption_done = False

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            [],
        )

    def test_storage_corruption_progress_dismissible_once_done(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "send_logs_progress"
        session.storage_corruption_active = True
        session.storage_corruption_done = True

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            ["Back"],
        )

    def test_dismiss_storage_corruption_progress_resets_state(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "send_logs_progress"
        session.view_positions = {"main": (2, 0)}
        session.storage_corruption_active = True
        session.storage_corruption_done = True
        session.storage_corruption_lost_awards = 3
        session.log_upload_progress_text = "3 pending achievements may not have synced."

        menu_sdl.MenuSdlSession.dismiss_storage_corruption_progress(session)

        self.assertEqual(session.view, "main")
        self.assertFalse(session.storage_corruption_active)
        self.assertFalse(session.storage_corruption_done)
        self.assertIsNone(session.storage_corruption_lost_awards)
        self.assertIsNone(session.log_upload_progress_text)

    def test_storage_corruption_result_text_no_awards_lost(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage_corruption_lost_awards = 0

        text = menu_sdl.MenuSdlSession.storage_corruption_result_text(session, True, "abc123")

        self.assertEqual(text, "No pending achievements were affected.\nSupport ID: abc123")
        self.assertNotIn("Discord", text)

    def test_storage_corruption_result_text_awards_lost_singular(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage_corruption_lost_awards = 1

        text = menu_sdl.MenuSdlSession.storage_corruption_result_text(session, True, "abc123")

        self.assertEqual(
            text,
            "1 pending achievement may not have synced.\n"
            "Support ID: abc123\n"
            "Please reach out on Discord.",
        )

    def test_storage_corruption_result_text_awards_lost_plural(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage_corruption_lost_awards = 3

        text = menu_sdl.MenuSdlSession.storage_corruption_result_text(session, True, "abc123")

        self.assertTrue(text.startswith("3 pending achievements may not have synced."))
        self.assertIn("Discord", text)

    def test_storage_corruption_result_text_unknown_defaults_to_cautious(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage_corruption_lost_awards = None

        text = menu_sdl.MenuSdlSession.storage_corruption_result_text(session, True, "abc123")

        self.assertIn("Support ID: abc123", text)
        self.assertIn("Discord", text)

    def test_storage_corruption_result_text_upload_failure(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage_corruption_lost_awards = 2

        text = menu_sdl.MenuSdlSession.storage_corruption_result_text(session, False, "network error")

        self.assertIn("Log upload failed: network error", text)
        self.assertIn("Discord", text)

    def test_smart_cache_prompt_labels(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "smart_cache_prompt"

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            ["Start Smart Cache", "Skip"],
        )

    def test_maybe_offer_smart_cache_opens_prompt_view(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage = object()
        session.config_data = {}
        session.view = "main"
        session.selected_index = 0
        session.scroll_offset = 0
        session.save_view_position = lambda _view=None: None
        session.reset_selection = lambda: None
        session.refresh_main_menu_state = lambda force=False: None
        session.refresh_cached_games = lambda: setattr(session, "cached_games", [])
        session.main_online = True
        session.main_logged_in = True

        original_should_offer_smart_cache = menu_sdl.should_offer_smart_cache
        try:
            menu_sdl.should_offer_smart_cache = lambda _storage, _config, **kwargs: (
                type(
                    "Status",
                    (),
                    {"found_history": True, "total_candidates": 7},
                )()
            )

            menu_sdl.MenuSdlSession.maybe_offer_smart_cache(session)

            self.assertEqual(session.view, "smart_cache_prompt")
            self.assertTrue(session.smart_cache_prompt_available)
            self.assertEqual(session.smart_cache_prompt_count, 7)
        finally:
            menu_sdl.should_offer_smart_cache = original_should_offer_smart_cache

    def test_status_text_for_smart_cache_prompt(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "smart_cache_prompt"
        session.smart_cache_prompt_count = 9

        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=True),
            "SMART CACHE: 9 recent games found",
        )

    def test_start_proxy_opens_smart_cache_prompt_when_eligible(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.message = None
        session.refresh_main_menu_state = lambda force=False: None
        session.refresh_cached_games = lambda: setattr(session, "cached_games", [])
        session.maybe_offer_smart_cache = lambda: setattr(
            session, "view", "smart_cache_prompt"
        )

        original_start_proxy_inline = menu_sdl.start_proxy_inline
        try:
            menu_sdl.start_proxy_inline = lambda: None

            menu_sdl.MenuSdlSession.start_proxy(session)

            self.assertEqual(session.view, "smart_cache_prompt")
            self.assertIsNone(session.message)
        finally:
            menu_sdl.start_proxy_inline = original_start_proxy_inline

    def test_maybe_offer_smart_cache_skips_auto_prompt_when_cached_games_exist(
        self,
    ) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.smart_cache_prompt_available = True
        session.smart_cache_prompt_count = 7
        session.storage = object()
        session.config_data = {}
        session.refresh_main_menu_state = lambda force=False: None
        session.refresh_cached_games = lambda: setattr(session, "cached_games", [object()])

        original_should_offer_smart_cache = menu_sdl.should_offer_smart_cache
        try:
            menu_sdl.should_offer_smart_cache = lambda *_args, **_kwargs: (_ for _ in ()).throw(
                AssertionError("should_offer_smart_cache should not be called when cache is non-empty")
            )

            menu_sdl.MenuSdlSession.maybe_offer_smart_cache(session)

            self.assertEqual(session.view, "main")
            self.assertFalse(session.smart_cache_prompt_available)
            self.assertEqual(session.smart_cache_prompt_count, 0)
        finally:
            menu_sdl.should_offer_smart_cache = original_should_offer_smart_cache

    def test_start_smart_cache_opens_cache_progress_view(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.smart_cache_in_progress = False
        session.config_data = {}
        session.storage = object()
        session.view = "smart_cache_prompt"
        session.reset_selection = lambda: setattr(session, "reset_called", True)

        original_smart_cache_paths = menu_sdl.smart_cache_paths
        original_estimate = menu_sdl.estimate_queue_for_paths
        original_run_smart_cache = menu_sdl.run_smart_cache
        original_thread = menu_sdl.threading.Thread
        try:
            menu_sdl.smart_cache_paths = lambda _storage, _config: [
                Path("/roms/tetris.gb"),
                Path("/roms/zelda.gbc"),
            ]
            menu_sdl.estimate_queue_for_paths = lambda _storage, paths: (
                menu_sdl.cache_queue.estimate_queue(len(paths), 0, 100, 0)
            )
            menu_sdl.run_smart_cache = lambda *_args, **_kwargs: (_ for _ in ()).throw(
                AssertionError("worker should not run in this test")
            )

            class FakeThread:
                def __init__(self, target, daemon):
                    self.target = target
                    self.daemon = daemon

                def start(self):
                    setattr(session, "thread_started", True)

            menu_sdl.threading.Thread = FakeThread

            menu_sdl.MenuSdlSession.start_smart_cache(session)

            self.assertEqual(session.view, "cache_progress")
            self.assertEqual(session.cache_progress_title, "Smart Cache")
            self.assertEqual(session.cache_progress_text, "Hashing 1/2: tetris.gb")
            self.assertEqual(session.cache_return_view, "main")
            self.assertTrue(session.thread_started)
        finally:
            menu_sdl.smart_cache_paths = original_smart_cache_paths
            menu_sdl.estimate_queue_for_paths = original_estimate
            menu_sdl.run_smart_cache = original_run_smart_cache
            menu_sdl.threading.Thread = original_thread

    def test_update_smart_cache_progress_uses_cache_progress_status_line(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)

        progress = type(
            "Progress",
            (),
            {"scanned": 2, "total": 5, "current_label": "Zelda.gbc", "phase": "hashing"},
        )()

        menu_sdl.MenuSdlSession.update_smart_cache_progress(session, progress)

        self.assertEqual(session.cache_progress_text, "Hashing 2/5: Zelda.gbc")

    def test_activate_game_actions_selected_uses_back_index_after_unlock_titles(
        self,
    ) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.active_game = type("Game", (), {"game_id": 10701, "title": "Tetris"})()
        session.selected_index = 3
        session.cached_games = []
        session.refresh_cached_games = lambda: None
        session.restore_view_position = lambda _view: None

        original_game_actions_unlock_titles = (
            menu_sdl.MenuSdlSession.game_actions_unlock_titles
        )
        try:
            menu_sdl.MenuSdlSession.game_actions_unlock_titles = lambda self: [
                "First Steps",
                "Commander",
            ]

            menu_sdl.MenuSdlSession.activate_game_actions_selected(session)

            self.assertIsNone(session.active_game)
            self.assertEqual(session.view, "cached_games")
        finally:
            menu_sdl.MenuSdlSession.game_actions_unlock_titles = (
                original_game_actions_unlock_titles
            )

    def test_render_home_logo_only_draws_on_main_view(self) -> None:
        fake_logo = type(
            "Logo",
            (),
            {"get_rect": lambda self, **kwargs: kwargs},
        )()

        main_session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        main_session.view = "main"
        main_session.width = 640
        main_session.logo_surface = fake_logo
        main_surface_calls = []
        main_session.surface = type(
            "Surface",
            (),
            {
                "blit": lambda self, surface, rect: main_surface_calls.append(
                    (surface, rect)
                )
            },
        )()
        main_session.load_logo_surface = lambda: None
        main_session.pygame = object()

        menu_sdl.MenuSdlSession.render_home_logo(main_session)

        self.assertEqual(len(main_surface_calls), 1)

        cached_session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        cached_session.view = "cached_games"
        cached_session.width = 640
        cached_session.logo_surface = fake_logo
        cached_session.surface = type(
            "Surface",
            (),
            {
                "blit": lambda self, surface, rect: (_ for _ in ()).throw(
                    AssertionError("should not blit")
                )
            },
        )()

        menu_sdl.MenuSdlSession.render_home_logo(cached_session)

    def test_navigate_advances_immediately_on_each_call(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.selected_index = 0
        session.scroll_offset = 0
        session.current_labels = lambda running=None: ["One", "Two", "Three"]
        session.item_start_y = lambda: 100
        session.item_gap = lambda: 28
        session.ensure_selection_visible = lambda items, start_y, gap: None

        menu_sdl.MenuSdlSession.navigate(session, 1)
        menu_sdl.MenuSdlSession.navigate(session, 1)

        self.assertEqual(session.selected_index, 2)

    def make_scroll_session(self, item_count: int, page_size: int = 8):
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.selected_index = 0
        session.scroll_offset = 0
        session.key_repeat = menu_sdl.KeyRepeat(delay=0.4, interval=0.06)
        session.current_labels = lambda running=None: [str(i) for i in range(item_count)]
        session.item_start_y = lambda: 100
        session.item_gap = lambda: 28
        session.item_positions = lambda items, start_y, gap: list(range(len(items)))
        session.visible_end_offset = lambda positions, offset, start_y: page_size
        session.ensure_selection_visible = lambda items, start_y, gap: None
        return session

    def test_navigate_without_wrap_stops_at_the_ends(self) -> None:
        session = self.make_scroll_session(3)

        menu_sdl.MenuSdlSession.navigate(session, -1, wrap=False)
        self.assertEqual(session.selected_index, 0)

        session.selected_index = 2
        menu_sdl.MenuSdlSession.navigate(session, 1, wrap=False)
        self.assertEqual(session.selected_index, 2)

        menu_sdl.MenuSdlSession.navigate(session, 1)
        self.assertEqual(session.selected_index, 0)

    def test_page_jumps_a_full_page_in_a_long_list(self) -> None:
        session = self.make_scroll_session(30, page_size=8)

        menu_sdl.MenuSdlSession.page(session, 1)
        self.assertEqual(session.selected_index, 8)

        menu_sdl.MenuSdlSession.page(session, -1)
        self.assertEqual(session.selected_index, 0)

    def test_page_stops_at_the_first_and_last_item(self) -> None:
        session = self.make_scroll_session(30, page_size=8)

        menu_sdl.MenuSdlSession.page(session, -1)
        self.assertEqual(session.selected_index, 0)

        session.selected_index = 27
        menu_sdl.MenuSdlSession.page(session, 1)
        self.assertEqual(session.selected_index, 29)
        menu_sdl.MenuSdlSession.page(session, 1)
        self.assertEqual(session.selected_index, 29)

    def test_page_moves_one_item_when_the_list_fits_on_screen(self) -> None:
        session = self.make_scroll_session(5, page_size=8)

        menu_sdl.MenuSdlSession.page(session, 1)
        self.assertEqual(session.selected_index, 1)

        menu_sdl.MenuSdlSession.page(session, -1)
        menu_sdl.MenuSdlSession.page(session, -1)
        self.assertEqual(session.selected_index, 4)

    def test_held_scroll_key_repeats_until_released(self) -> None:
        session = self.make_scroll_session(30)
        steps = []
        session.navigate = lambda delta, wrap=True: steps.append((delta, wrap))

        with patch.object(menu_sdl.time, "monotonic", lambda: 10.0):
            menu_sdl.MenuSdlSession.scroll(session, 1)
        with patch.object(menu_sdl.time, "monotonic", lambda: 10.2):
            menu_sdl.MenuSdlSession.handle_key_repeat(session)
        with patch.object(menu_sdl.time, "monotonic", lambda: 10.4):
            menu_sdl.MenuSdlSession.handle_key_repeat(session)
        menu_sdl.MenuSdlSession.release_scroll_key(session, up=False, down=True)
        with patch.object(menu_sdl.time, "monotonic", lambda: 11.0):
            menu_sdl.MenuSdlSession.handle_key_repeat(session)

        self.assertEqual(steps, [(1, True), (1, False)])

    def test_raw_input_holds_down_then_any_other_key_cancels_the_repeat(self) -> None:
        session = self.make_scroll_session(30)
        session.view = "cached_games"
        session.handle_calibration_key = lambda _key: False
        session.is_confirm_key = lambda _key: False
        session.is_cancel_key = lambda _key: False
        session.browser_at_switchable_root = lambda: False
        batches = [
            [(menu_sdl.KEY_DOWN, True)],
            [(menu_sdl.KEY_RIGHT, True)],
        ]
        session.pending_key_events = lambda: batches.pop(0)

        with patch.object(menu_sdl.time, "monotonic", lambda: 10.0):
            menu_sdl.MenuSdlSession.handle_raw_input(session)
            self.assertEqual(session.key_repeat.direction, 1)
            menu_sdl.MenuSdlSession.handle_raw_input(session)

        self.assertEqual(session.key_repeat.direction, 0)
        self.assertEqual(session.selected_index, 9)

    def test_raw_shoulder_buttons_page_when_they_do_not_switch_the_root(self) -> None:
        session = self.make_scroll_session(30)
        session.view = "cached_games"
        session.handle_calibration_key = lambda _key: False
        session.is_confirm_key = lambda _key: False
        session.is_cancel_key = lambda _key: False
        session.browser_at_switchable_root = lambda: False
        session.pending_key_events = lambda: [(menu_sdl.BTN_TR, True)]

        menu_sdl.MenuSdlSession.handle_raw_input(session)

        self.assertEqual(session.selected_index, 8)

    def test_pending_awards_labels_do_not_include_blank_spacer_rows(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "pending_awards"
        session.pending_awards = [
            type(
                "Award",
                (),
                {
                    "game_title": "Tetris",
                    "detail_text": "First Line | 2026-01-01 12:00 | 5pts.",
                },
            )(),
            type(
                "Award",
                (),
                {
                    "game_title": "Mega Man",
                    "detail_text": "Boss Down | 2026-01-01 12:05 | 10pts.",
                },
            )(),
        ]

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            [
                "Tetris",
                "First Line | 2026-01-01 12:00 | 5pts.",
                "Mega Man",
                "Boss Down | 2026-01-01 12:05 | 10pts.",
                "Back",
            ],
        )

    def test_file_browser_item_positions_add_gap_after_add_folder(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "file_browser"
        session.cached_games = []
        session.browser_has_cacheable_files = lambda: True

        positions = menu_sdl.MenuSdlSession.item_positions(
            session,
            ["Add folder", "..", "game.gba", "Cancel"],
            100,
            30,
        )

        self.assertEqual(positions, [100, 144, 174, 204])

    def test_pending_awards_uses_item_font_for_game_rows(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "pending_awards"
        session.pending_awards = [object(), object()]
        session.title_font = object()
        session.item_font = object()

        self.assertIs(
            menu_sdl.MenuSdlSession.item_font_for_index(session, 0),
            session.item_font,
        )
        self.assertIs(
            menu_sdl.MenuSdlSession.item_font_for_index(session, 1),
            session.item_font,
        )
        self.assertIs(
            menu_sdl.MenuSdlSession.item_font_for_index(session, 2),
            session.item_font,
        )
        self.assertIs(
            menu_sdl.MenuSdlSession.item_font_for_index(session, 4),
            session.item_font,
        )

    def test_activate_pending_awards_selected_uses_two_rows_per_award(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.pending_awards = [object(), object()]
        session.selected_index = 2
        session.active_pending_award = None
        session.save_view_position = lambda _view: None
        session.reset_selection = lambda: None

        menu_sdl.MenuSdlSession.activate_pending_awards_selected(session)

        self.assertIs(session.active_pending_award, session.pending_awards[1])
        self.assertEqual(session.view, "pending_award_actions")

    def test_activate_file_browser_selected_starts_folder_cache_from_top_action(
        self,
    ) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.browser_dir = Path("/roms/current")
        session.browser_root = None
        session.browser_entries = []
        session.selected_index = 0
        session.browser_has_cacheable_files = lambda: True
        session.start_folder_cache_for_browser_dir = lambda: setattr(
            session, "started_folder_cache", True
        )

        original_resolve_rom_root = menu_sdl.resolve_rom_root
        original_load_config = menu_sdl.load_config
        try:
            menu_sdl.resolve_rom_root = lambda _config: Path("/roms")
            menu_sdl.load_config = lambda: {}

            menu_sdl.MenuSdlSession.activate_file_browser_selected(session)

            self.assertTrue(session.started_folder_cache)
        finally:
            menu_sdl.resolve_rom_root = original_resolve_rom_root
            menu_sdl.load_config = original_load_config

    def test_activate_file_browser_selected_starts_single_rom_cache(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        browser_dir = Path("/roms")
        rom_entry = Path("/roms/game.gba")
        session.browser_dir = browser_dir
        session.browser_root = None
        session.browser_entries = [rom_entry]
        session.selected_index = 0
        session.browser_has_cacheable_files = lambda: False
        session.start_single_rom_cache = lambda path: setattr(
            session, "cached_path", path
        )

        original_resolve_rom_root = menu_sdl.resolve_rom_root
        original_load_config = menu_sdl.load_config
        try:
            menu_sdl.resolve_rom_root = lambda _config: browser_dir
            menu_sdl.load_config = lambda: {}

            menu_sdl.MenuSdlSession.activate_file_browser_selected(session)

            self.assertEqual(session.cached_path, rom_entry)
        finally:
            menu_sdl.resolve_rom_root = original_resolve_rom_root
            menu_sdl.load_config = original_load_config

    def test_cached_games_labels_list_add_roms_watch_folders_and_smart_cache(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cached_games"
        session.main_online = True
        session.cached_games = [type("Game", (), {"title": "Tetris", "game_id": 1, "console_id": 4})()]

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            ["Add ROMs", "Watch folders", "Start Smart Cache", "Game Boy (1)", "Clear cache", "Back"],
        )

    def test_preview_target_game_matches_selected_row_of_the_platform(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "platform_games"
        session.main_online = True
        games = [type("Game", (), {"title": t, "game_id": i, "console_id": 4})() for i, t in enumerate("ABCD")]
        session.cached_games = games
        session.platform_id = 4
        session.selected_index = 3

        self.assertIs(menu_sdl.MenuSdlSession.preview_target_game(session), games[3])

    def test_preview_target_game_is_empty_on_the_platform_list(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cached_games"
        session.main_online = False
        session.cached_games = [type("Game", (), {"title": "A", "game_id": 1, "console_id": 4})()]
        session.selected_index = 0

        self.assertIsNone(menu_sdl.MenuSdlSession.preview_target_game(session))

    def test_proxy_running_outside_main_reads_service_status_at_most_once_per_interval(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cached_games"
        reads = []
        session.read_proxy_running = lambda: reads.append(1) or True

        with patch.object(menu_sdl.time, "monotonic", return_value=100.0):
            for _ in range(60):
                self.assertTrue(menu_sdl.MenuSdlSession.proxy_running(session))
        self.assertEqual(len(reads), 1)

        with patch.object(
            menu_sdl.time,
            "monotonic",
            return_value=100.0 + menu_sdl.MAIN_MENU_STATE_REFRESH_SECONDS,
        ):
            menu_sdl.MenuSdlSession.proxy_running(session)
        self.assertEqual(len(reads), 2)

    def test_render_game_preview_does_not_retry_a_missing_image_every_frame(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        game = type("Game", (), {"title": "Tetris", "game_id": 7})()
        session.preview_target_game = lambda: game
        session.preview_surface = None
        session.preview_game_id = None
        loads = []
        session.load_game_preview_surface = lambda g: loads.append(g.game_id)

        settled = 100.0 + menu_sdl.PREVIEW_SETTLE_SECONDS
        with patch.object(menu_sdl.time, "monotonic", return_value=100.0):
            menu_sdl.MenuSdlSession.render_game_preview(session)
        with patch.object(menu_sdl.time, "monotonic", return_value=settled):
            for _ in range(60):
                menu_sdl.MenuSdlSession.render_game_preview(session)
        self.assertEqual(loads, [7])

        with patch.object(
            menu_sdl.time,
            "monotonic",
            return_value=settled + menu_sdl.PREVIEW_RETRY_SECONDS,
        ):
            menu_sdl.MenuSdlSession.render_game_preview(session)
        self.assertEqual(loads, [7, 7])

    def test_render_game_preview_loads_nothing_while_scrolling(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        games = [type("Game", (), {"title": f"G{i}", "game_id": i})() for i in range(1, 11)]
        current = {"game": games[0]}
        session.preview_target_game = lambda: current["game"]
        session.preview_surface = None
        session.preview_game_id = None
        loads = []
        session.load_game_preview_surface = lambda g: loads.append(g.game_id) or FakePreviewSurface()
        session.surface = FakeScreen()
        session.width = 640
        session.current_achievement_preview_surface = lambda: None

        for step, game in enumerate(games):
            current["game"] = game
            with patch.object(menu_sdl.time, "monotonic", return_value=100.0 + step * 0.1):
                menu_sdl.MenuSdlSession.render_game_preview(session)
        self.assertEqual(loads, [])

        with patch.object(menu_sdl.time, "monotonic", return_value=110.0):
            menu_sdl.MenuSdlSession.render_game_preview(session)
        self.assertEqual(loads, [10])

    def test_render_game_preview_reuses_decoded_images(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        tetris = type("Game", (), {"title": "Tetris", "game_id": 7})()
        zelda = type("Game", (), {"title": "Zelda", "game_id": 8})()
        current = {"game": tetris}
        session.preview_target_game = lambda: current["game"]
        session.preview_surface = None
        session.preview_game_id = None
        loads = []
        session.load_game_preview_surface = lambda g: loads.append(g.game_id) or FakePreviewSurface()
        session.surface = FakeScreen()
        session.width = 640
        session.current_achievement_preview_surface = lambda: None

        for game, start in ((tetris, 100.0), (zelda, 110.0), (tetris, 120.0)):
            current["game"] = game
            for now in (start, start + 1.0):
                with patch.object(menu_sdl.time, "monotonic", return_value=now):
                    menu_sdl.MenuSdlSession.render_game_preview(session)

        self.assertEqual(loads, [7, 8])

    def test_activate_cached_games_selected_starts_smart_cache_from_third_item(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cached_games"
        session.cached_games = []
        session.selected_index = 2
        session.current_labels = lambda: [
            "Add ROMs",
            "Watch folders",
            "Start Smart Cache",
            "Clear cache",
            "Back",
        ]
        session.start_smart_cache = lambda: setattr(session, "smart_cache_started", True)

        menu_sdl.MenuSdlSession.activate_cached_games_selected(session)

        self.assertTrue(session.smart_cache_started)

    def test_finish_cache_progress_returns_to_file_browser_for_single_rom(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.cache_result = ("Cached game.gba", 0.0)
        session.cache_progress_text = None
        session.cache_progress_title = "Caching: game.gba"
        session.cache_return_view = "file_browser"
        session.cache_return_browser_dir = Path("/roms")
        session.cache_return_browser_restore = True
        session.refresh_cached_games = lambda: setattr(session, "refreshed", True)
        session.set_browser_dir = lambda path, restore=False: setattr(
            session, "browser_restore", (path, restore)
        )

        menu_sdl.MenuSdlSession.finish_cache_progress(session)

        self.assertEqual(session.view, "file_browser")
        self.assertEqual(session.browser_restore, (Path("/roms"), True))
        self.assertIsNone(session.cache_progress_title)

    def test_finish_cache_progress_returns_to_cached_games_for_folder_cache(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.cache_result = ("Folder cache complete", 0.0)
        session.cache_progress_text = None
        session.cache_progress_title = "Caching: current"
        session.cache_completed = True
        session.cache_completion_message = "Scanned 4, cached 3, skipped 1"
        session.cache_return_view = "cached_games"
        session.cache_return_browser_dir = Path("/roms")
        session.cache_return_browser_restore = False
        session.refresh_cached_games = lambda: setattr(session, "refreshed", True)
        session.restore_view_position = lambda view: setattr(session, "restored", view)

        menu_sdl.MenuSdlSession.finish_cache_progress(session)

        self.assertEqual(session.view, "cached_games")
        self.assertEqual(session.restored, "cached_games")
        self.assertIsNone(session.cache_progress_title)
        self.assertIsNone(session.cache_completion_message)

    def test_finish_cache_progress_returns_to_main_for_smart_cache(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.cache_result = None
        session.cache_progress_text = None
        session.cache_progress_title = "Smart Cache"
        session.cache_completed = True
        session.cache_completion_message = "Scanned 4, cached 3, skipped 1"
        session.cache_return_view = "main"
        session.cache_return_browser_dir = None
        session.cache_return_browser_restore = False
        session.refresh_cached_games = lambda: setattr(session, "refreshed", True)
        session.refresh_main_menu_state = lambda force=False: setattr(
            session, "main_refreshed", force
        )
        session.restore_view_position = lambda view: setattr(session, "restored", view)

        menu_sdl.MenuSdlSession.finish_cache_progress(session)

        self.assertEqual(session.view, "main")
        self.assertTrue(session.main_refreshed)
        self.assertEqual(session.restored, "main")

    def test_cache_progress_uses_static_title_and_preparing_status(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cache_progress"
        session.cache_progress_title = "Caching: Pokemon"
        session.cache_progress_text = "Preparing cache..."

        self.assertEqual(
            menu_sdl.MenuSdlSession.title_for_view(session),
            "Caching: Pokemon",
        )
        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=False),
            "Preparing cache...",
        )

    def test_cache_counts_reload_the_list_only_when_they_change(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cached_games"
        session.cache_counts = (5, 10)
        counts = iter([(5, 10), (6, 9)])
        reloads = []
        session.read_cache_counts = lambda: next(counts)
        session.refresh_cached_games = lambda: reloads.append(True)
        clock = iter([100.0, 102.0, 106.0])
        original_monotonic = menu_sdl.time.monotonic
        try:
            menu_sdl.time.monotonic = lambda: next(clock)

            menu_sdl.MenuSdlSession.refresh_cache_counts(session)
            menu_sdl.MenuSdlSession.refresh_cache_counts(session)
            self.assertEqual([], reloads)
            menu_sdl.MenuSdlSession.refresh_cache_counts(session)
        finally:
            menu_sdl.time.monotonic = original_monotonic

        self.assertEqual([True], reloads)

    def test_queue_status_tells_when_the_next_batch_runs(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage = object()
        session.queued_count = 0
        self.assertIsNone(menu_sdl.MenuSdlSession.read_queue_status(session))

        session.queued_count = 158
        with patch.object(menu_sdl.cache_queue, "draining_elsewhere", return_value=True):
            self.assertEqual(
                "CACHING NOW", menu_sdl.MenuSdlSession.read_queue_status(session)
            )

        with patch.object(menu_sdl.cache_queue, "draining_elsewhere", return_value=False), \
                patch.object(menu_sdl, "current_millis", return_value=1_000), \
                patch.object(menu_sdl, "format_clock_time", lambda millis: f"at {millis}"):
            with patch.object(menu_sdl.cache_budget, "next_available_at", return_value=5_000):
                self.assertEqual("NEXT BATCH: at 5000", menu_sdl.MenuSdlSession.read_queue_status(session))
            with patch.object(menu_sdl.cache_budget, "next_available_at", return_value=1_000):
                self.assertEqual("NEXT BATCH: SOON", menu_sdl.MenuSdlSession.read_queue_status(session))

    def test_cache_counts_are_not_polled_during_other_views(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cache_progress"
        session.read_cache_counts = lambda: self.fail("must not poll")

        menu_sdl.MenuSdlSession.refresh_cache_counts(session)

    def test_clear_cache_returns_to_the_top_of_the_list(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage = object()
        session.clear_cache_return_view = "cached_games"
        session.view_positions = {"cached_games": (42, 30)}
        session.selected_index = 1
        session.scroll_offset = 0
        session.refresh_cached_games = lambda: None
        original_clear = menu_sdl.clear_cached_games
        try:
            menu_sdl.clear_cached_games = lambda _storage: None

            menu_sdl.MenuSdlSession.clear_cache_and_return(session)
        finally:
            menu_sdl.clear_cached_games = original_clear

        self.assertEqual("cached_games", session.view)
        self.assertEqual((0, 0), (session.selected_index, session.scroll_offset))
        self.assertNotIn("cached_games", session.view_positions)

    def test_bulk_run_within_one_window_is_cached_right_away(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage = object()
        runs = []
        original_estimate = menu_sdl.estimate_queue_for_paths
        try:
            menu_sdl.estimate_queue_for_paths = lambda _storage, paths: (
                menu_sdl.cache_queue.estimate_queue(len(paths), 0, 100, 0)
            )

            menu_sdl.MenuSdlSession.start_bulk_run(session, [Path("a.nes")] * 100, "file_browser", runs.append)
        finally:
            menu_sdl.estimate_queue_for_paths = original_estimate

        self.assertEqual([True], runs)

    def test_large_bulk_run_is_confirmed_then_left_to_the_background(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.storage = object()
        session.reset_selection = lambda: None
        session.selected_index = 0
        runs = []
        original_estimate = menu_sdl.estimate_queue_for_paths
        try:
            menu_sdl.estimate_queue_for_paths = lambda _storage, paths: (
                menu_sdl.cache_queue.estimate_queue(len(paths), 0, 100, 0)
            )

            menu_sdl.MenuSdlSession.start_bulk_run(session, [Path("a.nes")] * 250, "file_browser", runs.append)
            self.assertEqual("queue_confirm", session.view)
            self.assertEqual([], runs)

            menu_sdl.MenuSdlSession.activate_queue_confirm_selected(session)
        finally:
            menu_sdl.estimate_queue_for_paths = original_estimate

        self.assertEqual([False], runs)

    def test_update_cache_progress_uses_current_item_status_line(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)

        progress = type(
            "Progress",
            (),
            {"scanned": 1, "total": 3, "current_label": "Pokemon Red", "phase": "caching"},
        )()

        menu_sdl.MenuSdlSession.update_cache_progress(session, progress)

        self.assertEqual(
            session.cache_progress_text,
            "Caching 1/3: Pokemon Red",
        )

    def test_cache_progress_labels_show_back_when_complete(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cache_progress"
        session.cache_completed = True

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            ["Back"],
        )

    def test_cache_progress_labels_show_abort_while_running(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cache_progress"
        session.cache_completed = False

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            ["Abort"],
        )

    def test_cache_progress_status_uses_completion_message_when_done(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cache_progress"
        session.cache_completed = True
        session.cache_completion_message = "Scanned 4, cached 3, skipped 1"

        self.assertEqual(
            menu_sdl.MenuSdlSession.status_text(session, running=False),
            "Scanned 4, cached 3, skipped 1",
        )

    def test_activate_selected_finishes_cache_progress_when_back_selected(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cache_progress"
        session.cache_completed = True
        session.selected_index = 0
        session.finish_cache_progress = lambda: setattr(session, "finished", True)

        menu_sdl.MenuSdlSession.activate_selected(session)

        self.assertTrue(session.finished)

    def test_activate_selected_aborts_cache_progress_when_running(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "cache_progress"
        session.cache_completed = False
        session.selected_index = 0
        session.abort_cache_progress = lambda: setattr(session, "aborted", True)

        menu_sdl.MenuSdlSession.activate_selected(session)

        self.assertTrue(session.aborted)

    def test_abort_cache_progress_sets_abort_state(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.cache_completed = False
        session.cache_abort_requested = False
        session.cache_progress_text = "Caching 1/4: Tetris"

        menu_sdl.MenuSdlSession.abort_cache_progress(session)

        self.assertTrue(session.cache_abort_requested)
        self.assertEqual(session.cache_progress_text, "Aborting...")

    def test_start_single_rom_cache_shows_abort_menu_while_running(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.save_browser_position = lambda: None
        session.browser_dir = Path("/roms")

        original_load_config = menu_sdl.load_config
        original_add_rom_to_cache = menu_sdl.add_rom_to_cache
        original_thread = menu_sdl.threading.Thread
        try:
            menu_sdl.load_config = lambda: {}
            menu_sdl.add_rom_to_cache = lambda *_args, **_kwargs: (_ for _ in ()).throw(
                AssertionError("worker should not run in this test")
            )

            class FakeThread:
                def __init__(self, target, daemon):
                    self.target = target
                    self.daemon = daemon

                def start(self):
                    setattr(session, "thread_started", True)

            menu_sdl.threading.Thread = FakeThread

            menu_sdl.MenuSdlSession.start_single_rom_cache(
                session,
                Path("/roms/game.gba"),
            )

            self.assertEqual(session.view, "cache_progress")
            self.assertEqual(
                menu_sdl.MenuSdlSession.labels(session, running=False),
                ["Abort"],
            )
        finally:
            menu_sdl.load_config = original_load_config
            menu_sdl.add_rom_to_cache = original_add_rom_to_cache
            menu_sdl.threading.Thread = original_thread

    def test_is_logged_in_uses_cached_main_menu_state_without_config(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.main_logged_in = True
        session.refresh_main_menu_state = lambda force=False: None

        self.assertTrue(menu_sdl.MenuSdlSession.is_logged_in(session))

    def test_game_actions_unlock_titles_uses_cached_values_for_active_game(
        self,
    ) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.active_game = type("Game", (), {"game_id": 42})()
        session.active_game_unlock_game_id = 42
        session.active_game_unlock_titles_cached = ["First Steps"]
        session.refresh_active_game_unlocks = lambda: (_ for _ in ()).throw(
            AssertionError("should not refresh unlocks")
        )

        self.assertEqual(
            menu_sdl.MenuSdlSession.game_actions_unlock_titles(session),
            ["First Steps"],
        )

    def test_handle_events_ignores_joystick_events(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.running = True
        session.handle_key = lambda _key: (_ for _ in ()).throw(
            AssertionError("keyboard handler should not run")
        )
        session.navigate = lambda _delta: (_ for _ in ()).throw(
            AssertionError("joystick navigation should not run")
        )

        class FakePygame:
            QUIT = 1
            KEYDOWN = 2
            KEYUP = 5
            JOYHATMOTION = 3
            JOYBUTTONDOWN = 4

            class event:
                @staticmethod
                def get():
                    return [
                        type(
                            "Event",
                            (),
                            {"type": FakePygame.JOYHATMOTION, "value": (1, 0)},
                        )(),
                        type(
                            "Event", (), {"type": FakePygame.JOYBUTTONDOWN, "button": 0}
                        )(),
                    ]

        session.pygame = FakePygame

        menu_sdl.MenuSdlSession.handle_events(session)

        self.assertTrue(session.running)

    def test_current_achievement_preview_surface_uses_selected_unlock(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "game_actions"
        session.selected_index = 2
        session.active_game = type("Game", (), {"game_id": 10701})()
        session.game_actions_unlock_titles = lambda: ["First Steps", "Commander"]
        session.achievement_preview_surface = None
        session.achievement_preview_game_id = None
        session.achievement_preview_title = None
        session.load_achievement_preview_surface = lambda game_id, title: (
            game_id,
            title,
        )

        self.assertEqual(
            menu_sdl.MenuSdlSession.current_achievement_preview_surface(session),
            (10701, "Commander"),
        )

    def test_current_achievement_preview_surface_is_none_off_unlock_row(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "game_actions"
        session.selected_index = 0
        session.active_game = type("Game", (), {"game_id": 10701})()
        session.game_actions_unlock_titles = lambda: ["First Steps"]
        session.achievement_preview_surface = "stale"
        session.achievement_preview_game_id = 10701
        session.achievement_preview_title = "First Steps"

        self.assertIsNone(
            menu_sdl.MenuSdlSession.current_achievement_preview_surface(session)
        )

    def test_install_update_uses_cached_asset_url_without_refresh(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.main_update_asset_url = "https://example.com/installer.sh"
        session.message = None
        session.render = lambda: None
        session.dismiss_update_prompt = lambda: None
        session.storage = type("Storage", (), {"close": lambda self: None})()
        session.input_handles = []
        session.pygame = type(
            "Pygame",
            (),
            {
                "quit": lambda self: None,
                "event": type("Event", (), {"pump": staticmethod(lambda: None)})(),
            },
        )()

        original_update_status = menu_sdl.update_status
        original_close_input_devices = menu_sdl.close_input_devices
        original_stop_proxy_inline = menu_sdl.stop_proxy_inline
        original_execv = menu_sdl.os.execv
        captured = {}
        use_platform(self, knulli_platform.PLATFORM)
        try:
            menu_sdl.update_status = lambda *args, **kwargs: (_ for _ in ()).throw(
                AssertionError("should not refresh update status")
            )
            menu_sdl.close_input_devices = lambda _handles: None
            menu_sdl.stop_proxy_inline = lambda: None
            menu_sdl.os.execv = lambda path, argv: captured.setdefault("exec", (path, argv))
            session.show_update_progress = lambda _message: None

            def fake_install(url, progress):
                captured["url"] = url
                return ["/tmp/installer.sh"]

            with patch.object(knulli_platform.PLATFORM, "install_update", fake_install):
                menu_sdl.MenuSdlSession.install_update(session)

            self.assertEqual(captured["url"], "https://example.com/installer.sh")
            self.assertEqual(captured["exec"], ("/tmp/installer.sh", ["/tmp/installer.sh"]))
        finally:
            menu_sdl.update_status = original_update_status
            menu_sdl.close_input_devices = original_close_input_devices
            menu_sdl.stop_proxy_inline = original_stop_proxy_inline
            menu_sdl.os.execv = original_execv


class SupportMeTests(unittest.TestCase):
    def test_support_me_appears_in_main_labels(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "main"
        session.usage_consent_seen = True
        session.cached_games = []
        session.pending_awards = []
        session.storage = object()

        original_load_config = menu_sdl.load_config
        original_autostart_supported = menu_sdl.autostart_supported
        original_online_check = menu_sdl.online_check
        original_is_logged_in = menu_sdl.MenuSdlSession.is_logged_in
        try:
            menu_sdl.load_config = lambda: {}
            menu_sdl.autostart_supported = lambda _config: False
            menu_sdl.online_check = lambda _config: True
            menu_sdl.MenuSdlSession.is_logged_in = lambda self, _config=None: True

            labels = menu_sdl.MenuSdlSession.labels(session, running=False)

            self.assertIn("Support me", labels)
        finally:
            menu_sdl.load_config = original_load_config
            menu_sdl.autostart_supported = original_autostart_supported
            menu_sdl.online_check = original_online_check
            menu_sdl.MenuSdlSession.is_logged_in = original_is_logged_in

    def test_support_me_labels_offer_monthly_and_onetime(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me"

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False),
            ["Monthly", "One time", "Back"],
        )

    def test_support_me_monthly_labels_match_tier_table(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me_monthly"

        expected = [label for label, _key, _qr in menu_sdl.SUPPORT_MONTHLY_TIERS] + ["Back"]
        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False), expected
        )

    def test_support_me_qr_labels_is_back_only(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me_qr"

        self.assertEqual(
            menu_sdl.MenuSdlSession.labels(session, running=False), ["Back"]
        )

    def test_activate_support_me_selected_monthly_opens_monthly_view(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me"
        session.selected_index = 0

        original_current_labels = menu_sdl.MenuSdlSession.current_labels
        original_save_view_position = menu_sdl.MenuSdlSession.save_view_position
        original_restore_view_position = menu_sdl.MenuSdlSession.restore_view_position
        try:
            menu_sdl.MenuSdlSession.current_labels = lambda self, running=None: [
                "Monthly",
                "One time",
                "Back",
            ]
            menu_sdl.MenuSdlSession.save_view_position = lambda self, key: None
            menu_sdl.MenuSdlSession.restore_view_position = lambda self, key: None

            menu_sdl.MenuSdlSession.activate_support_me_selected(session)

            self.assertEqual(session.view, "support_me_monthly")
        finally:
            menu_sdl.MenuSdlSession.current_labels = original_current_labels
            menu_sdl.MenuSdlSession.save_view_position = original_save_view_position
            menu_sdl.MenuSdlSession.restore_view_position = (
                original_restore_view_position
            )

    def test_activate_support_me_selected_onetime_opens_qr_with_onetime_tier(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me"
        session.selected_index = 1

        original_current_labels = menu_sdl.MenuSdlSession.current_labels
        original_save_view_position = menu_sdl.MenuSdlSession.save_view_position
        original_reset_selection = menu_sdl.MenuSdlSession.reset_selection
        try:
            menu_sdl.MenuSdlSession.current_labels = lambda self, running=None: [
                "Monthly",
                "One time",
                "Back",
            ]
            menu_sdl.MenuSdlSession.save_view_position = lambda self, key: None
            menu_sdl.MenuSdlSession.reset_selection = lambda self: None

            menu_sdl.MenuSdlSession.activate_support_me_selected(session)

            self.assertEqual(session.view, "support_me_qr")
            self.assertEqual(session.support_selected_tier, "onetime")
            self.assertEqual(session.support_qr_return_view, "support_me")
        finally:
            menu_sdl.MenuSdlSession.current_labels = original_current_labels
            menu_sdl.MenuSdlSession.save_view_position = original_save_view_position
            menu_sdl.MenuSdlSession.reset_selection = original_reset_selection

    def test_activate_support_me_monthly_selected_picks_correct_tier(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me_monthly"
        tier_labels = [label for label, _key, _qr in menu_sdl.SUPPORT_MONTHLY_TIERS]
        session.selected_index = 2  # third tier

        original_current_labels = menu_sdl.MenuSdlSession.current_labels
        original_save_view_position = menu_sdl.MenuSdlSession.save_view_position
        original_reset_selection = menu_sdl.MenuSdlSession.reset_selection
        try:
            menu_sdl.MenuSdlSession.current_labels = lambda self, running=None: [
                *tier_labels,
                "Back",
            ]
            menu_sdl.MenuSdlSession.save_view_position = lambda self, key: None
            menu_sdl.MenuSdlSession.reset_selection = lambda self: None

            menu_sdl.MenuSdlSession.activate_support_me_monthly_selected(session)

            self.assertEqual(session.view, "support_me_qr")
            self.assertEqual(
                session.support_selected_tier, menu_sdl.SUPPORT_MONTHLY_TIERS[2][1]
            )
            self.assertEqual(session.support_qr_return_view, "support_me_monthly")
        finally:
            menu_sdl.MenuSdlSession.current_labels = original_current_labels
            menu_sdl.MenuSdlSession.save_view_position = original_save_view_position
            menu_sdl.MenuSdlSession.reset_selection = original_reset_selection

    def test_dismiss_support_me_qr_returns_to_tracked_view(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.support_selected_tier = "monthly_5"
        session.support_qr_return_view = "support_me_monthly"

        original_restore_view_position = menu_sdl.MenuSdlSession.restore_view_position
        try:
            menu_sdl.MenuSdlSession.restore_view_position = lambda self, key: None

            menu_sdl.MenuSdlSession.dismiss_support_me_qr(session)

            self.assertIsNone(session.support_selected_tier)
            self.assertEqual(session.view, "support_me_monthly")
        finally:
            menu_sdl.MenuSdlSession.restore_view_position = (
                original_restore_view_position
            )

    def test_go_back_from_support_me_returns_to_main(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me"

        original_save_view_position = menu_sdl.MenuSdlSession.save_view_position
        original_restore_view_position = menu_sdl.MenuSdlSession.restore_view_position
        try:
            menu_sdl.MenuSdlSession.save_view_position = lambda self, key: None
            menu_sdl.MenuSdlSession.restore_view_position = lambda self, key: None

            menu_sdl.MenuSdlSession.go_back(session)

            self.assertEqual(session.view, "main")
        finally:
            menu_sdl.MenuSdlSession.save_view_position = original_save_view_position
            menu_sdl.MenuSdlSession.restore_view_position = (
                original_restore_view_position
            )

    def test_go_back_from_support_me_qr_dismisses(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me_qr"
        session.support_selected_tier = "onetime"
        session.support_qr_return_view = "support_me"

        original_restore_view_position = menu_sdl.MenuSdlSession.restore_view_position
        try:
            menu_sdl.MenuSdlSession.restore_view_position = lambda self, key: None

            menu_sdl.MenuSdlSession.go_back(session)

            self.assertEqual(session.view, "support_me")
            self.assertIsNone(session.support_selected_tier)
        finally:
            menu_sdl.MenuSdlSession.restore_view_position = (
                original_restore_view_position
            )

    def test_support_qr_display_label_and_path_for_onetime(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.support_selected_tier = "onetime"

        self.assertEqual(
            menu_sdl.MenuSdlSession.support_qr_display_label(session), "Scan to Donate"
        )
        self.assertEqual(
            menu_sdl.MenuSdlSession.support_qr_path(session), menu_sdl.SUPPORT_ONETIME_QR
        )

    def test_support_qr_display_label_and_path_for_monthly_tier(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        label, key, qr_path = menu_sdl.SUPPORT_MONTHLY_TIERS[0]
        session.support_selected_tier = key

        self.assertEqual(
            menu_sdl.MenuSdlSession.support_qr_display_label(session),
            f"Scan to Donate {label}",
        )
        self.assertEqual(menu_sdl.MenuSdlSession.support_qr_path(session), qr_path)

    def test_wrap_text_to_width_breaks_on_pixel_width(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)

        class FixedWidthFont:
            def size(self, text: str) -> tuple[int, int]:
                return (len(text) * 10, 20)

        max_width = 39
        lines = menu_sdl.MenuSdlSession.wrap_text_to_width(
            session, "one two three four five", FixedWidthFont(), max_width
        )

        # Every wrapped line fits within max_width, except a lone word that's
        # too wide on its own (the wrapper never splits a single word).
        for line in lines:
            self.assertTrue(len(line) * 10 <= max_width or " " not in line)
        self.assertEqual(" ".join(lines), "one two three four five")

    def test_support_monthly_preview_tier_key_returns_none_outside_view(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me"

        self.assertIsNone(
            menu_sdl.MenuSdlSession.support_monthly_preview_tier_key(session)
        )

    def test_support_monthly_preview_tier_key_maps_selected_index_to_tier(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me_monthly"
        session.selected_index = 3

        original_current_labels = menu_sdl.MenuSdlSession.current_labels
        try:
            tier_labels = [label for label, _key, _qr in menu_sdl.SUPPORT_MONTHLY_TIERS]
            menu_sdl.MenuSdlSession.current_labels = lambda self, running=None: [
                *tier_labels,
                "Back",
            ]

            self.assertEqual(
                menu_sdl.MenuSdlSession.support_monthly_preview_tier_key(session),
                menu_sdl.SUPPORT_MONTHLY_TIERS[3][1],
            )
        finally:
            menu_sdl.MenuSdlSession.current_labels = original_current_labels

    def test_support_monthly_preview_tier_key_returns_none_for_back(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "support_me_monthly"
        tier_labels = [label for label, _key, _qr in menu_sdl.SUPPORT_MONTHLY_TIERS]
        session.selected_index = len(tier_labels)  # the trailing "Back" row

        original_current_labels = menu_sdl.MenuSdlSession.current_labels
        try:
            menu_sdl.MenuSdlSession.current_labels = lambda self, running=None: [
                *tier_labels,
                "Back",
            ]

            self.assertIsNone(
                menu_sdl.MenuSdlSession.support_monthly_preview_tier_key(session)
            )
        finally:
            menu_sdl.MenuSdlSession.current_labels = original_current_labels

    def test_load_support_qr_surface_caches_large_and_small_separately(self) -> None:
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.support_qr_surface_cache = {
            "monthly_5:large": "LARGE_SURFACE",
            "monthly_5:small": "SMALL_SURFACE",
        }

        self.assertEqual(
            menu_sdl.MenuSdlSession.load_support_qr_surface(
                session, "monthly_5", large=True
            ),
            "LARGE_SURFACE",
        )
        self.assertEqual(
            menu_sdl.MenuSdlSession.load_support_qr_surface(
                session, "monthly_5", large=False
            ),
            "SMALL_SURFACE",
        )


class WatchBrowserTests(unittest.TestCase):
    def setUp(self) -> None:
        self._temp_dir = tempfile.TemporaryDirectory()
        self.store = Storage(database_path=Path(self._temp_dir.name) / "test.sqlite3")

    def tearDown(self) -> None:
        self.store.close()
        self._temp_dir.cleanup()

    def make_session(self, folder: Path, mode: str = menu_sdl.BROWSER_MODE_WATCH):
        session = menu_sdl.MenuSdlSession.__new__(menu_sdl.MenuSdlSession)
        session.view = "file_browser"
        session.browser_mode = mode
        session.browser_dir = folder
        session.browser_root = folder
        session.browser_entries = []
        session.browser_listing_cache = {}
        session.browser_watched = set()
        session.storage = self.store
        session.message = None
        session.browser_has_cacheable_files = lambda: True
        session.proxy_running = lambda: True
        return session

    def labels(self, session) -> list[str]:
        with patch.object(menu_sdl, "resolve_rom_root", lambda _config: session.browser_root), patch.object(
            menu_sdl, "load_config", lambda: {}
        ):
            return menu_sdl.MenuSdlSession.labels(session, running=False)

    def test_watch_mode_offers_watch_this_folder_first(self) -> None:
        session = self.make_session(Path("/roms"))
        session.browser_entries = [Path("/roms/gba")]

        self.assertEqual(self.labels(session), ["Watch this folder", "gba", "Cancel"])

    def test_watch_mode_offers_stop_for_a_watched_folder_and_marks_watched_subfolders(self) -> None:
        session = self.make_session(Path("/roms"))
        session.browser_watched = {"/roms", "/roms/gba"}
        session.browser_entries = [Path("/roms/gba"), Path("/roms/nes")]

        self.assertEqual(
            self.labels(session),
            ["Stop watching this folder", "gba (watching)", "nes", "Cancel"],
        )

    def test_add_mode_keeps_add_folder_and_plain_names(self) -> None:
        session = self.make_session(Path("/roms"), mode=menu_sdl.BROWSER_MODE_ADD)
        session.browser_watched = {"/roms/gba"}
        session.browser_entries = [Path("/roms/gba")]

        self.assertEqual(self.labels(session), ["Add folder", "gba", "Cancel"])

    def test_title_depends_on_mode(self) -> None:
        session = self.make_session(Path("/roms"))
        self.assertEqual(menu_sdl.MenuSdlSession.title_for_view(session), "Watch folders")

        session.browser_mode = menu_sdl.BROWSER_MODE_ADD
        self.assertEqual(menu_sdl.MenuSdlSession.title_for_view(session), "Add ROMs")

    def test_selecting_the_first_entry_toggles_watching_in_watch_mode(self) -> None:
        session = self.make_session(Path("/roms"))
        session.selected_index = 0
        session.toggle_watch_for_browser_dir = lambda: setattr(session, "toggled", True)
        session.start_folder_cache_for_browser_dir = lambda: setattr(session, "cached", True)

        with patch.object(menu_sdl, "resolve_rom_root", lambda _config: Path("/roms")), patch.object(
            menu_sdl, "load_config", lambda: {}
        ):
            menu_sdl.MenuSdlSession.activate_file_browser_selected(session)

        self.assertTrue(getattr(session, "toggled", False))
        self.assertFalse(getattr(session, "cached", False))

    def test_toggle_watches_then_stops_watching(self) -> None:
        session = self.make_session(Path("/roms"))
        config: dict = {}
        saved: list[dict] = []

        with patch.object(menu_sdl, "load_config", lambda: config), patch(
            "linux.raofflineproxy.watch_folders.save_config", lambda data: saved.append(dict(data))
        ):
            menu_sdl.MenuSdlSession.toggle_watch_for_browser_dir(session)
            self.assertEqual(session.browser_watched, {"/roms"})
            self.assertEqual(session.message[0], "Watching folder")

            menu_sdl.MenuSdlSession.toggle_watch_for_browser_dir(session)
            self.assertEqual(session.browser_watched, set())
            self.assertEqual(session.message[0], "Stopped watching folder")

        self.assertEqual(saved[0]["watched_folders"], ["/roms"])
        self.assertEqual(saved[1]["watched_folders"], [])

    def test_toggle_tells_the_user_when_the_proxy_is_stopped(self) -> None:
        session = self.make_session(Path("/roms"))
        session.proxy_running = lambda: False

        with patch.object(menu_sdl, "load_config", lambda: {}), patch(
            "linux.raofflineproxy.watch_folders.save_config", lambda _data: None
        ):
            menu_sdl.MenuSdlSession.toggle_watch_for_browser_dir(session)

        self.assertEqual(session.message[0], "Watching folder, starts with the proxy")

    def test_set_browser_dir_hides_files_in_watch_mode(self) -> None:
        session = self.make_session(Path("/roms"))
        session.restore_browser_position = lambda _path: None
        session.reset_selection = lambda: None
        entries = [Path("/roms/gba"), Path("/roms/game.gba")]

        with patch.object(menu_sdl, "list_browser_entries", lambda _path: entries), patch.object(
            Path, "is_dir", lambda self: self.name == "gba"
        ), patch.object(menu_sdl, "load_config", lambda: {}):
            menu_sdl.MenuSdlSession.set_browser_dir(session, Path("/roms"))

        self.assertEqual(session.browser_entries, [Path("/roms/gba")])

    def test_browser_labels_do_not_walk_the_directory(self) -> None:
        session = self.make_session(Path("/roms"), menu_sdl.BROWSER_MODE_ADD)
        del session.browser_has_cacheable_files
        session.restore_browser_position = lambda _path: None
        session.reset_selection = lambda: None
        entries = [Path("/roms/gba")]

        with patch.object(menu_sdl, "list_browser_entries", lambda _path: entries), patch.object(
            menu_sdl, "load_config", lambda: {}
        ):
            menu_sdl.MenuSdlSession.set_browser_dir(session, Path("/roms"))

        def fail(*_args, **_kwargs):
            raise AssertionError("labels walked the file system")

        with patch.object(Path, "iterdir", fail), patch.object(Path, "is_dir", fail), patch.object(
            Path, "is_file", fail
        ), patch.object(menu_sdl, "load_config", fail):
            labels = menu_sdl.MenuSdlSession.labels(session, running=False)

        self.assertEqual(labels[0], session.browser_action_label())
        self.assertIn("Cancel", labels)

    def test_browser_lists_each_folder_once_until_the_browser_reopens(self) -> None:
        session = self.make_session(Path("/roms"), menu_sdl.BROWSER_MODE_ADD)
        session.restore_browser_position = lambda _path: None
        session.reset_selection = lambda: None
        calls: list[Path] = []

        def listing(path: Path) -> list[Path]:
            calls.append(path)
            return [path / "game.gba"]

        with patch.object(menu_sdl, "list_browser_entries", listing), patch.object(
            menu_sdl, "load_config", lambda: {}
        ):
            menu_sdl.MenuSdlSession.set_browser_dir(session, Path("/roms/gba"))
            menu_sdl.MenuSdlSession.set_browser_dir(session, Path("/roms"))
            menu_sdl.MenuSdlSession.set_browser_dir(session, Path("/roms/gba"))
            self.assertEqual(calls, [Path("/roms/gba"), Path("/roms")])

            session.browser_listing_cache.clear()
            menu_sdl.MenuSdlSession.set_browser_dir(session, Path("/roms/gba"))
            self.assertEqual(len(calls), 3)

    def test_browser_without_roms_has_no_add_folder_row(self) -> None:
        session = self.make_session(Path("/roms"), menu_sdl.BROWSER_MODE_ADD)
        del session.browser_has_cacheable_files
        session.restore_browser_position = lambda _path: None
        session.reset_selection = lambda: None

        with patch.object(menu_sdl, "list_browser_entries", lambda _path: []), patch.object(
            menu_sdl, "load_config", lambda: {}
        ):
            menu_sdl.MenuSdlSession.set_browser_dir(session, Path("/roms"))
            labels = menu_sdl.MenuSdlSession.labels(session, running=False)

        self.assertEqual(labels, ["Cancel"])


if __name__ == "__main__":
    unittest.main()
