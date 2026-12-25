package com.raofflineproxy.service

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.util.Log
import androidx.core.content.edit
import com.raofflineproxy.PrefsConstants
import com.raofflineproxy.adb.AdbEmulators
import com.raofflineproxy.adb.AdbHelper
import com.raofflineproxy.adb.AdbPatchRunner
import com.raofflineproxy.adb.AdbPatchStore
import com.raofflineproxy.adb.AdbSetupOperation
import com.raofflineproxy.adb.AdbRuntimeOverrides
import com.raofflineproxy.isLoopbackPortAvailable
import com.raofflineproxy.data.AppDatabase
import com.raofflineproxy.proxy.loadLoginCredentials
import com.raofflineproxy.ui.BroadcastPatchResult
import com.raofflineproxy.ui.ConfigPatchResult
import com.raofflineproxy.ui.Emulator
import com.raofflineproxy.ui.EmulatorSupport
import com.raofflineproxy.ui.broadcastDisabledResult
import com.raofflineproxy.ui.broadcastNotPatchedResult
import com.raofflineproxy.ui.configDisabledResult
import com.raofflineproxy.ui.configNotPatchedResult
import com.raofflineproxy.ui.hardcoreWasEnabled
import com.raofflineproxy.ui.isPatchedThisRun
import com.raofflineproxy.ui.loadConfigSafUri
import com.raofflineproxy.ui.loadEmulatorSupport
import com.raofflineproxy.ui.patchBroadcastCfg
import com.raofflineproxy.ui.patchConfigCfg
import com.raofflineproxy.ui.requireConfigOverride
import com.raofflineproxy.ui.revertBroadcastCfg
import com.raofflineproxy.ui.revertConfigCfg
import kotlinx.coroutines.runBlocking

private const val TAG = "RAProxy/HeadlessProxy"

internal enum class HeadlessStartResult { Started, NoEmulatorEnabled, PortUnavailable, PatchFailed }

/** Starts and stops the proxy without the UI, for boot and for other apps: patches the emulators
 *  the same way the UI does and rolls the patches back when a start fails. */
internal object HeadlessProxy {

    fun start(context: Context): HeadlessStartResult {
        val emulatorSupport = loadEmulatorSupport(context)
        if (!emulatorSupport.canStartProxy) return HeadlessStartResult.NoEmulatorEnabled
        if (!isLoopbackPortAvailable(PrefsConstants.loadProxyPort(context))) return HeadlessStartResult.PortUnavailable
        CasualStart.decide(context)

        val prefs = context.getSharedPreferences(PrefsConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val started = if (PrefsConstants.loadWirelessDebuggingPatchingEnabled(context)) {
            startWithWirelessDebugging(context, prefs, emulatorSupport)
        } else {
            startWithAutomaticPatching(context, prefs, emulatorSupport)
        }
        return if (started) HeadlessStartResult.Started else HeadlessStartResult.PatchFailed
    }

    /** Stopping the service reverts what it patched in onDestroy. */
    fun stop(context: Context) {
        val wasRunning = ProxyService.isRunning(context)
        ProxyService.stop(context)
        if (!wasRunning) revertPatchedEmulatorConfigs(context)
        if (PrefsConstants.loadWirelessDebuggingPatchingEnabled(context)) runThroughHelper(context, AdbSetupOperation.RestoreOnStop, emptyList())
    }

    /** The helper only answers off the main thread; boot runs on it, but no helper runs at boot. */
    private fun runThroughHelper(context: Context, operation: AdbSetupOperation, emulators: List<Emulator>) {
        if (Looper.getMainLooper().isCurrentThread) return
        if (operation == AdbSetupOperation.RestoreOnStop && AdbPatchStore.loadAll(context).isEmpty()) return
        val helper = AdbHelper.aliveClient(context) ?: return
        val result = runCatching { AdbPatchRunner(context, helper).run(operation, emulators) }
        Log.i(TAG, "helper ${operation.name}: ${result.map { it.success }.getOrElse { it::class.simpleName }}")
    }

    private fun startWithWirelessDebugging(
        context: Context,
        prefs: SharedPreferences,
        emulatorSupport: EmulatorSupport
    ): Boolean {
        val unpatched = AdbEmulators.missing(context, emulatorSupport)
        if (unpatched.isNotEmpty()) runThroughHelper(context, AdbSetupOperation.Patch, unpatched)
        val missing = AdbEmulators.missing(context, emulatorSupport)
        if (missing.isNotEmpty()) Log.w(TAG, "wireless debugging setup missing for ${missing.map { it.prefsId }}")
        val credentials = runBlocking { loadLoginCredentials(AppDatabase.getInstance(context)) }
        val runtimeFailure = AdbRuntimeOverrides.patch(context, prefs, emulatorSupport, credentials)
        val broadcastResults = patchBroadcastEmulators(context, prefs, emulatorSupport)

        if (runtimeFailure == null && broadcastResults.values.all { it.success }) {
            ProxyService.start(context)
            return true
        }
        return false
    }

    private fun startWithAutomaticPatching(
        context: Context,
        prefs: SharedPreferences,
        emulatorSupport: EmulatorSupport
    ): Boolean {
        prefs.edit { remove(PrefsConstants.KEY_SKIP_NEXT_CFG_REVERT) }
        undoLeftoverCasualStart(context, prefs)

        val configResults = Emulator.CONFIG_MANAGED.associateWith { emulator ->
            patchConfigAndPersist(context, prefs, emulator, emulatorSupport.isEnabled(emulator))
        }
        val broadcastResults = patchBroadcastEmulators(context, prefs, emulatorSupport)

        val patchedEmulators = emulatorSupport.enabled.filter { emulator ->
            configResults[emulator]?.let { isConfigReadyForAutostart(true, it) }
                ?: broadcastResults.getValue(emulator).success
        }

        if (patchedEmulators.size == emulatorSupport.enabled.size) {
            ProxyService.start(context)
            return true
        }

        rollbackAutomaticPatching(context, prefs, patchedEmulators, configResults)
        return false
    }

    /** A power-off never stops the proxy, so hardcore can still be off from a casual start before it. */
    private fun undoLeftoverCasualStart(context: Context, prefs: SharedPreferences) {
        Emulator.CONFIG_MANAGED
            .filter { prefs.isPatchedThisRun(it) && prefs.hardcoreWasEnabled(it) }
            .forEach { emulator ->
                val result = revertConfigCfg(
                    context = context,
                    emulator = emulator,
                    treeUri = loadConfigSafUri(context, emulator),
                    restoreHardcore = true
                )
                Log.i(TAG, "${emulator.displayName} hardcore given back after a power-off: ${result.success}")
            }
    }

    private fun rollbackAutomaticPatching(
        context: Context,
        prefs: SharedPreferences,
        patchedEmulators: List<Emulator>,
        configResults: Map<Emulator, ConfigPatchResult>
    ) {
        patchedEmulators.forEach { emulator ->
            val config = emulator.configOverride
            if (config == null) {
                if (revertBroadcastCfg(context, emulator).success) {
                    prefs.edit { remove(emulator.patchedThisRunPrefsKey) }
                }
                return@forEach
            }

            val result = revertConfigCfg(
                context = context,
                emulator = emulator,
                treeUri = loadConfigSafUri(context, emulator),
                restoreHardcore = configResults.getValue(emulator).hardcoreWasEnabled
            )
            if (result.success && result.copyBackPath == null) {
                prefs.edit {
                    remove(emulator.hardcoreWasEnabledPrefsKey)
                    remove(emulator.patchedThisRunPrefsKey)
                }
            }
        }
    }

    private fun isConfigReadyForAutostart(enabled: Boolean, result: ConfigPatchResult): Boolean =
        !enabled || (result.success && !result.needsSafGrant && !result.invalidSafGrant && result.copyBackPath == null)

    private fun patchConfigAndPersist(
        context: Context,
        prefs: SharedPreferences,
        emulator: Emulator,
        enabled: Boolean
    ): ConfigPatchResult {
        val config = requireConfigOverride(emulator)
        val credentials = if (enabled && config.needsCredentials) {
            runBlocking { loadLoginCredentials(AppDatabase.getInstance(context)) }
        } else {
            null
        }

        val result = if (enabled) {
            patchConfigCfg(context, emulator, loadConfigSafUri(context, emulator), credentials)
        } else {
            configDisabledResult(emulator)
        }

        prefs.edit {
            if (isConfigReadyForAutostart(enabled, result) && !result.skippedNotInstalled) {
                putBoolean(emulator.hardcoreWasEnabledPrefsKey, result.hardcoreWasEnabled)
                putBoolean(emulator.patchedThisRunPrefsKey, true)
            } else {
                remove(emulator.hardcoreWasEnabledPrefsKey)
                remove(emulator.patchedThisRunPrefsKey)
            }
        }

        return result
    }

    private fun patchBroadcastEmulators(
        context: Context,
        prefs: SharedPreferences,
        emulatorSupport: EmulatorSupport
    ): Map<Emulator, BroadcastPatchResult> = Emulator.BROADCAST_MANAGED.associateWith { emulator ->
        val result = if (emulatorSupport.isEnabled(emulator)) {
            patchBroadcastCfg(context, emulator)
        } else {
            broadcastDisabledResult(emulator)
        }

        if (result.success && !result.skippedNotInstalled) {
            prefs.edit { putBoolean(emulator.patchedThisRunPrefsKey, true) }
        } else {
            prefs.edit { remove(emulator.patchedThisRunPrefsKey) }
        }

        result
    }
}

/** Reverts every emulator patched during this run, unless the UI already did. */
internal fun revertPatchedEmulatorConfigs(context: Context) {
    val prefs = context.getSharedPreferences(PrefsConstants.PREFS_NAME, Context.MODE_PRIVATE)
    if (prefs.getBoolean(PrefsConstants.KEY_SKIP_NEXT_CFG_REVERT, false)) {
        prefs.edit { remove(PrefsConstants.KEY_SKIP_NEXT_CFG_REVERT) }
        Log.i(TAG, "Skipping RetroArch cfg revert; UI already handled it")
        return
    }

    val configResults = Emulator.CONFIG_MANAGED.associateWith { emulator ->
        val config = requireConfigOverride(emulator)
        if (prefs.getBoolean(emulator.patchedThisRunPrefsKey, false)) {
            revertConfigCfg(
                context = context,
                emulator = emulator,
                treeUri = loadConfigSafUri(context, emulator),
                restoreHardcore = prefs.getBoolean(emulator.hardcoreWasEnabledPrefsKey, false)
            )
        } else {
            configNotPatchedResult(emulator)
        }
    }
    val broadcastResults = Emulator.BROADCAST_MANAGED.associateWith { emulator ->
        if (prefs.getBoolean(emulator.patchedThisRunPrefsKey, false)) {
            revertBroadcastCfg(context, emulator)
        } else {
            broadcastNotPatchedResult(emulator)
        }
    }

    configResults.forEach { (emulator, result) ->
        if (!result.success || result.copyBackPath != null) return@forEach
        prefs.edit {
            remove(emulator.hardcoreWasEnabledPrefsKey)
            remove(emulator.patchedThisRunPrefsKey)
        }
        Log.i(TAG, "${emulator.displayName} config reverted during proxy shutdown")
    }
    broadcastResults.forEach { (emulator, result) ->
        if (!result.success) return@forEach
        prefs.edit { remove(emulator.patchedThisRunPrefsKey) }
        Log.i(TAG, "${emulator.displayName} host override reverted during proxy shutdown")
    }

    val failedConfig = configResults.values.firstOrNull { !it.success || it.copyBackPath != null }
    val failedBroadcast = broadcastResults.values.firstOrNull { !it.success }
    val reason = when {
        failedConfig != null -> failedConfig.copyBackPath
            ?.let { "${failedConfig.message} copyBackPath=$it" }
            ?: failedConfig.message
        failedBroadcast != null -> failedBroadcast.message
        else -> return
    }
    Log.w(TAG, "Failed to revert emulator config during proxy shutdown: $reason")
}
