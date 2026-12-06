package com.raofflineproxy.adb

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.raofflineproxy.R
import com.raofflineproxy.proxyValue
import com.raofflineproxy.ui.MainUiState
import com.raofflineproxy.ui.MainViewModel
import com.raofflineproxy.ui.SnackbarManager
import kotlinx.coroutines.launch

internal object AdbSetupSection {

    fun bind(fragment: Fragment, root: View, viewModel: MainViewModel) {
        val section = root.findViewById<View>(R.id.section_adb_setup)
        if (!AdbSetupService.isSupported()) {
            section.visibility = View.GONE
            return
        }
        section.visibility = View.VISIBLE
        val status = root.findViewById<TextView>(R.id.tv_adb_setup_status)
        val toggle = root.findViewById<SwitchCompat>(R.id.cb_wireless_debugging)

        toggle.setOnClickListener {
            viewModel.setWirelessDebuggingEnabled(toggle.isChecked)
            toggle.isChecked = viewModel.state.value.wirelessDebuggingEnabled
        }

        fragment.viewLifecycleOwner.lifecycleScope.launch {
            fragment.viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state ->
                    if (toggle.isChecked != state.wirelessDebuggingEnabled) toggle.isChecked = state.wirelessDebuggingEnabled
                    toggle.isEnabled = !state.adbSetupWorking && !state.proxyToggleInProgress
                    status.text = statusText(fragment.requireContext(), state)
                    status.visibility = if (status.text.isNullOrEmpty()) View.GONE else View.VISIBLE
                }
            }
        }
    }

    private fun statusText(context: Context, state: MainUiState): String {
        if (state.adbSetupWorking) return context.getString(R.string.adb_setup_status_working)
        if (!state.wirelessDebuggingEnabled) return ""
        val proxy = proxyValue(context)
        val patched = AdbPatchStore.loadAll(context)
        val skipped = AdbEmulators.ALL.filter { AdbPatchStore.isSkipped(context, it) }
        val main = when {
            patched.isEmpty() && skipped.isEmpty() -> context.getString(R.string.adb_setup_status_none)
            patched.isEmpty() -> null
            patched.any { !it.coversProxy(proxy) } -> context.getString(
                R.string.adb_setup_status_port_changed,
                patched.filterNot { it.coversProxy(proxy) }.joinToString { it.emulator.displayName }
            )
            else -> context.getString(R.string.adb_setup_status_active, patched.joinToString { it.emulator.displayName }, proxy)
        }
        val skippedText = skipped.takeIf { it.isNotEmpty() }?.let { list ->
            context.getString(R.string.adb_setup_status_skipped, list.joinToString { it.displayName })
        }
        return listOfNotNull(main, skippedText).joinToString("\n")
    }
}

internal object AdbSetupDialogs {

    fun showInstructions(context: Context) {
        AlertDialog.Builder(context)
            .setTitle(R.string.adb_setup_instructions_title)
            .setMessage(R.string.adb_setup_instructions)
            .setPositiveButton(R.string.adb_setup_open_settings) { _, _ -> openDeveloperOptions(context) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun showPpssppFolderPrompt(context: Context, onChoose: () -> Unit) {
        AlertDialog.Builder(context)
            .setTitle(R.string.adb_setup_ppsspp_folder_title)
            .setMessage(R.string.adb_setup_ppsspp_folder_message)
            .setPositiveButton(R.string.adb_setup_ppsspp_folder_choose) { _, _ -> onChoose() }
            .setNegativeButton(R.string.adb_setup_ppsspp_folder_later, null)
            .show()
    }

    private fun openDeveloperOptions(context: Context) {
        val enabled = Settings.Global.getInt(
            context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0
        ) == 1
        if (!enabled) {
            SnackbarManager.showError(context.getString(R.string.adb_setup_dev_options_missing))
            return
        }
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            SnackbarManager.showError(context.getString(R.string.adb_setup_dev_options_missing))
        }
    }
}
