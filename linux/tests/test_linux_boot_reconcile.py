import unittest
from unittest import mock

from linux.raofflineproxy import main
from linux.raofflineproxy.platforms import onion as onion_platform


class ApplyProxyTests(unittest.TestCase):
    def test_apply_proxy_patches_and_starts_service(self) -> None:
        with (
            mock.patch.object(main, "remove_stale_hook"),
            mock.patch.object(
                main,
                "patch_retroarch_cfg",
                return_value={"already_patched": False, "changed": True},
            ),
            mock.patch.object(main, "enforce_patched_cfg"),
            mock.patch.object(main, "with_casual_decision", side_effect=dict),
            mock.patch.object(
                main,
                "patch_batocera_conf",
                return_value={"previous": {}, "path": None, "exists": False},
            ),
            mock.patch.object(main, "load_patch_state", return_value={}),
            mock.patch.object(main, "save_patch_state"),
            mock.patch.object(
                main,
                "start_service_process",
                return_value={"already_running": False, "pid": 7},
            ) as start_service,
        ):
            output = main._apply_proxy({}, "/runtime/retroarch.cfg")

        start_service.assert_called_once()
        self.assertIn("Patched retroarch.cfg", output)
        self.assertIn("Service started (pid 7)", output)

    def test_apply_proxy_rejects_unsupported_onion_build(self) -> None:
        with (
            mock.patch.object(
                onion_platform.PLATFORM, "unsupported_reason", return_value="Unsupported OnionOS build"
            ),
            mock.patch.object(onion_platform.PLATFORM, "detect", return_value=True),
            mock.patch.object(main, "start_service_process") as start_service,
        ):
            with self.assertRaises(RuntimeError):
                main._apply_proxy({}, "/runtime/retroarch.cfg")

        start_service.assert_not_called()


class RevertProxyConfigTests(unittest.TestCase):
    def test_revert_without_state_uses_presence_strip(self) -> None:
        with (
            mock.patch.object(main, "remove_stale_hook"),
            mock.patch.object(main, "load_patch_state", return_value={}),
            mock.patch.object(main, "revert_batocera_conf", return_value={"exists": False}),
            mock.patch.object(
                main, "revert_retroarch_cfg", return_value={"changed": True}
            ) as revert_cfg,
            mock.patch.object(main, "start_service_process") as start_service,
        ):
            output = main._revert_proxy_config({}, "/runtime/retroarch.cfg")

        revert_cfg.assert_called_once_with("/runtime/retroarch.cfg", config_data={})
        start_service.assert_not_called()
        self.assertEqual(output[-1], "Reverted retroarch.cfg")

    def test_revert_prefers_saved_state(self) -> None:
        state = {"cfg_path": "/saved/retroarch.cfg", "batocera_previous": {}}
        with (
            mock.patch.object(main, "remove_stale_hook"),
            mock.patch.object(main, "load_patch_state", return_value=state),
            mock.patch.object(main, "revert_batocera_conf", return_value={"exists": False}),
            mock.patch.object(
                main, "revert_retroarch_cfg", return_value={"changed": True}
            ) as revert_cfg,
        ):
            main._revert_proxy_config({}, "/runtime/retroarch.cfg")

        revert_cfg.assert_called_once_with(
            "/saved/retroarch.cfg", state, config_data={}
        )


class BootReconcileDispatchTests(unittest.TestCase):
    def _run(self, argv):
        with (
            mock.patch.object(main.sys, "argv", ["raofflineproxy", *argv]),
            mock.patch.object(main, "configure_logging"),
            mock.patch.object(main, "load_config", return_value={}),
            mock.patch.object(main, "detect_retroarch_cfg", return_value="/runtime/retroarch.cfg"),
            mock.patch.object(main, "_apply_proxy", return_value=[]) as apply_proxy,
            mock.patch.object(main, "_revert_proxy_config", return_value=[]) as revert_config,
            mock.patch.object(main, "is_autostart_enabled") as autostart,
        ):
            autostart.return_value = argv == ["boot-reconcile"] and self._autostart_on
            main.main()
        return apply_proxy, revert_config

    def test_boot_reconcile_on_applies_proxy(self) -> None:
        self._autostart_on = True
        apply_proxy, revert_config = self._run(["boot-reconcile"])
        apply_proxy.assert_called_once()
        revert_config.assert_not_called()

    def test_boot_reconcile_off_reverts_config(self) -> None:
        self._autostart_on = False
        apply_proxy, revert_config = self._run(["boot-reconcile"])
        revert_config.assert_called_once()
        apply_proxy.assert_not_called()



class SecondaryRetroarchCfgWiringTests(unittest.TestCase):
    """The dArkOS 32-bit cfg is only patched because _patch_emulator_configs calls
    into it; nothing else in the suite notices if that call goes away."""

    def test_patch_reads_prior_state_before_the_primary_patch_drops_it(self) -> None:
        # save_patch_state() rewrites the whole file, so the primary patch below
        # wipes secondary_cfgs from disk. Reading it later would lose the
        # pre-patch values and make revert restore the proxy's own host.
        saved = [{"cfg_path": "/home/ark/.config/retroarch32/retroarch.cfg"}]
        with (
            mock.patch.object(main, "remove_stale_hook"),
            mock.patch.object(
                main,
                "patch_retroarch_cfg",
                return_value={"already_patched": False, "changed": True},
            ),
            mock.patch.object(main, "enforce_patched_cfg"),
            mock.patch.object(main, "with_casual_decision", side_effect=dict),
            mock.patch.object(
                main,
                "patch_batocera_conf",
                return_value={"previous": {}, "path": None, "exists": False},
            ),
            mock.patch.object(
                main, "load_patch_state", side_effect=[{"secondary_cfgs": saved}, {}]
            ),
            mock.patch.object(main, "save_patch_state"),
            mock.patch.object(main, "enforce_secondary_retroarch_cfgs"),
            mock.patch.object(
                main, "patch_secondary_retroarch_cfgs", return_value={"entries": []}
            ) as patch_secondary,
        ):
            main._patch_emulator_configs({}, "/runtime/retroarch.cfg")

        patch_secondary.assert_called_once_with({}, saved)

    def test_patch_reports_each_changed_secondary_cfg(self) -> None:
        entries = {"entries": [{"cfg_path": "/ark/retroarch32.cfg", "changed": True}]}
        with (
            mock.patch.object(main, "remove_stale_hook"),
            mock.patch.object(
                main,
                "patch_retroarch_cfg",
                return_value={"already_patched": False, "changed": True},
            ),
            mock.patch.object(main, "enforce_patched_cfg"),
            mock.patch.object(main, "with_casual_decision", side_effect=dict),
            mock.patch.object(
                main,
                "patch_batocera_conf",
                return_value={"previous": {}, "path": None, "exists": False},
            ),
            mock.patch.object(main, "load_patch_state", return_value={}),
            mock.patch.object(main, "save_patch_state"),
            mock.patch.object(main, "enforce_secondary_retroarch_cfgs"),
            mock.patch.object(
                main, "patch_secondary_retroarch_cfgs", return_value=entries
            ),
        ):
            output = main._patch_emulator_configs({}, "/runtime/retroarch.cfg")

        self.assertIn("Patched retroarch.cfg at /ark/retroarch32.cfg", output)

    def test_revert_passes_the_saved_entries_through(self) -> None:
        saved = [{"cfg_path": "/ark/retroarch32.cfg", "previous_host": ""}]
        state = {"cfg_path": "/saved/retroarch.cfg", "secondary_cfgs": saved}
        with (
            mock.patch.object(main, "remove_stale_hook"),
            mock.patch.object(main, "load_patch_state", return_value=state),
            mock.patch.object(main, "revert_batocera_conf", return_value={"exists": False}),
            mock.patch.object(main, "revert_retroarch_cfg", return_value={"changed": True}),
            mock.patch.object(
                main,
                "revert_secondary_retroarch_cfgs",
                return_value={"reverted": ["/ark/retroarch32.cfg"]},
            ) as revert_secondary,
        ):
            output = main._revert_proxy_config({}, "/runtime/retroarch.cfg")

        revert_secondary.assert_called_once_with({}, saved)
        self.assertIn("Reverted retroarch.cfg at /ark/retroarch32.cfg", output)


if __name__ == "__main__":
    unittest.main()
