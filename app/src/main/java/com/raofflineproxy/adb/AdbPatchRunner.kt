package com.raofflineproxy.adb

import android.content.Context
import android.util.Log
import com.raofflineproxy.PrefsConstants
import com.raofflineproxy.R
import com.raofflineproxy.data.AppDatabase
import com.raofflineproxy.proxy.loadLoginCredentials
import com.raofflineproxy.proxyValue
import com.raofflineproxy.service.CasualStart
import com.raofflineproxy.ui.Emulator
import com.raofflineproxy.ui.resolveInstalledPackage
import kotlinx.coroutines.runBlocking

private const val TAG = "RAProxy/AdbPatch"

/** Patches and restores the emulator files through any [RestrictedAdbShell]: a live Wireless
 *  debugging connection or the helper process. Blocking. */
internal class AdbPatchRunner(private val context: Context, private val shell: RestrictedAdbShell) {

    fun run(operation: AdbSetupOperation, emulators: List<Emulator>): AdbSetupStatus.Finished = when (operation) {
        AdbSetupOperation.Patch -> patch(emulators)
        AdbSetupOperation.Revert -> revert()
        AdbSetupOperation.RestoreOnStop -> restoreOnStop()
    }

    private fun patch(emulators: List<Emulator>): AdbSetupStatus.Finished {
        val proxy = proxyValue(context)
        CasualStart.decide(context)
        val patcher = AdbConfigPatcher(shell)
        val credentials = if (Emulator.Dolphin in emulators) {
            runBlocking { loadLoginCredentials(AppDatabase.getInstance(context)) }
        } else {
            null
        }
        val patched = mutableListOf<Emulator>()
        val skipped = mutableListOf<Emulator>()
        for (emulator in emulators) {
            val previous = AdbPatchStore.load(context, emulator)
            val installed = resolveInstalledPackage(context, emulator.packageCandidates)
            val knownPaths = if (emulator == Emulator.Ppsspp) AdbPatchStore.ppssppFolderPaths(context) else emptyList()
            val result = patcher.patch(emulator, listOfNotNull(installed), proxy, credentials, previous, knownPaths)
            Log.i(TAG, "patch ${emulator.prefsId} outcome=${result.outcome} pkg=${result.packageName} step=${result.failedStep} games=${result.gameSettings.size}")
            if (result.outcome == AdbCfgOutcome.CfgNotFound) {
                AdbPatchStore.setSkipped(context, emulator, true)
                skipped += emulator
                continue
            }
            if (!result.success) {
                return AdbSetupStatus.Finished(AdbSetupOperation.Patch, false, failureMessage(emulator, result))
            }
            AdbPatchStore.setSkipped(context, emulator, false)
            AdbPatchStore.save(context, emulator, AdbPatchState.afterPatch(emulator, previous, result, proxy))
            patched += emulator
        }
        val needsPpssppFolder = Emulator.Ppsspp in skipped
        val notice = listOfNotNull(
            skipped.filter { it != Emulator.Ppsspp }.takeIf { it.isNotEmpty() }?.let { list ->
                context.getString(R.string.adb_setup_patch_skipped, list.joinToString { it.displayName })
            },
            context.getString(R.string.adb_setup_ppsspp_not_found).takeIf { needsPpssppFolder }
        ).joinToString(" ").ifEmpty { null }
        val done = patched.takeIf { it.isNotEmpty() }?.let { list ->
            context.getString(R.string.adb_setup_patch_done, list.joinToString { it.displayName }, proxy)
        }
        val message = listOfNotNull(done, notice).joinToString(" ")
        return AdbSetupStatus.Finished(AdbSetupOperation.Patch, true, message, notice, needsPpssppFolder)
    }

    private fun revert(): AdbSetupStatus.Finished {
        val failure = revertAll()
        if (failure != null) return AdbSetupStatus.Finished(AdbSetupOperation.Revert, false, failure)
        AdbPatchStore.clearSkipped(context)
        PrefsConstants.saveWirelessDebuggingPatchingEnabled(context, false)
        revokeSecureSettings()
        AdbHelper.stop(context)
        return AdbSetupStatus.Finished(AdbSetupOperation.Revert, true, context.getString(R.string.adb_setup_revert_done))
    }

    private fun revokeSecureSettings() {
        if (!AdbWirelessSwitch.hasPermission(context)) return
        val result = runCatching { shell.run(AdbFileCommand.RevokeSecureSettings, null) }.getOrNull()
        Log.i(TAG, "revoke secure settings exit=${result?.exitCode} granted=${AdbWirelessSwitch.hasPermission(context)}")
    }

    private fun restoreOnStop(): AdbSetupStatus.Finished {
        val failure = revertAll()
            ?: return AdbSetupStatus.Finished(AdbSetupOperation.RestoreOnStop, true, context.getString(R.string.adb_setup_restore_done))
        return AdbSetupStatus.Finished(
            AdbSetupOperation.RestoreOnStop,
            false,
            context.getString(R.string.adb_setup_restore_failed, failure)
        )
    }

    private fun revertAll(): String? {
        val patcher = AdbConfigPatcher(shell)
        var failure: String? = null
        for (state in AdbPatchStore.loadAll(context)) {
            val result = patcher.revert(state)
            Log.i(TAG, "revert ${state.emulator.prefsId} outcome=${result.outcome} step=${result.failedStep} games=${result.gameSettings.size}")
            if (result.success || result.outcome == AdbCfgOutcome.CfgNotFound) {
                AdbPatchStore.save(context, state.emulator, null)
            } else {
                AdbPatchStore.save(context, state.emulator, state.copy(gameSettings = result.gameSettings))
                if (failure == null) failure = failureMessage(state.emulator, result)
            }
        }
        return failure
    }

    private fun failureMessage(emulator: Emulator, result: AdbCfgResult): String = when (result.outcome) {
        AdbCfgOutcome.EmulatorRunning -> context.getString(R.string.adb_setup_emulator_running, emulator.displayName)
        AdbCfgOutcome.CfgNotFound -> context.getString(R.string.adb_setup_cfg_not_found, emulator.displayName)
        else -> context.getString(R.string.adb_setup_write_failed, emulator.displayName, result.failedStep ?: result.outcome.name)
    }
}
