package com.raofflineproxy.adb

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import com.raofflineproxy.proxy.LoginCredentials
import com.raofflineproxy.proxyValue
import com.raofflineproxy.ui.ConfigPatchResult
import com.raofflineproxy.ui.Emulator
import com.raofflineproxy.ui.EmulatorSupport
import com.raofflineproxy.ui.clearPatchState
import com.raofflineproxy.ui.dolphinFullyHandledAtRuntime
import com.raofflineproxy.ui.hardcoreWasEnabled
import com.raofflineproxy.ui.isDolphinInstalled
import com.raofflineproxy.ui.isPatchedThisRun
import com.raofflineproxy.ui.isPpssppInstalled
import com.raofflineproxy.ui.patchDolphinCfg
import com.raofflineproxy.ui.patchPpssppCfg
import com.raofflineproxy.ui.recordPatched
import com.raofflineproxy.ui.resolveInstalledPackage
import com.raofflineproxy.ui.revertDolphinCfg
import com.raofflineproxy.ui.revertPpssppCfg
import com.raofflineproxy.ui.supportsPpssppBroadcastOverride

internal object AdbEmulators {
    val ALL: List<Emulator> = AdbConfigFile.entries.map { it.emulator }

    fun needsFilePatch(context: Context, emulator: Emulator): Boolean = when (emulator) {
        Emulator.RetroArch -> resolveInstalledPackage(context, emulator.packageCandidates) != null
        Emulator.Dolphin -> isDolphinInstalled(context) && !dolphinFullyHandledAtRuntime(context)
        Emulator.Ppsspp -> isPpssppInstalled(context) && !supportsPpssppBroadcastOverride(context)
        else -> false
    }

    fun managed(context: Context, support: EmulatorSupport): List<Emulator> =
        ALL.filter { support.isEnabled(it) && needsFilePatch(context, it) }

    fun missing(context: Context, support: EmulatorSupport): List<Emulator> =
        notPatched(context, support).filterNot { AdbPatchStore.isSkipped(context, it) }

    fun skipped(context: Context, support: EmulatorSupport): List<Emulator> =
        notPatched(context, support).filter { AdbPatchStore.isSkipped(context, it) }

    private fun notPatched(context: Context, support: EmulatorSupport): List<Emulator> {
        val proxy = proxyValue(context)
        return managed(context, support).filter { AdbPatchStore.load(context, it)?.coversProxy(proxy) != true }
    }

    fun runtimeOverride(context: Context, support: EmulatorSupport): List<Emulator> =
        ALL.filter { it != Emulator.RetroArch && support.isEnabled(it) && !needsFilePatch(context, it) }
}

internal fun adbStoragePathFromTreeUri(uri: Uri): String? = runCatching {
    if (uri.authority != "com.android.externalstorage.documents") return null
    storagePathFromTreeDocumentId(DocumentsContract.getTreeDocumentId(uri))
}.getOrNull()

internal object AdbRuntimeOverrides {
    private val EMULATORS = listOf(Emulator.Dolphin, Emulator.Ppsspp)

    fun patch(
        context: Context,
        prefs: SharedPreferences,
        support: EmulatorSupport,
        credentials: LoginCredentials?
    ): ConfigPatchResult? {
        for (emulator in AdbEmulators.runtimeOverride(context, support)) {
            val result = when (emulator) {
                Emulator.Dolphin -> patchDolphinCfg(context, null, credentials)
                Emulator.Ppsspp -> patchPpssppCfg(context, null)
                else -> continue
            }
            if (!result.success) return result
            if (!result.skippedNotInstalled) prefs.recordPatched(emulator, result.hardcoreWasEnabled)
        }
        return null
    }

    fun revert(context: Context, prefs: SharedPreferences): ConfigPatchResult? {
        var failure: ConfigPatchResult? = null
        for (emulator in EMULATORS) {
            if (!prefs.isPatchedThisRun(emulator)) continue
            val restore = prefs.hardcoreWasEnabled(emulator)
            val result = if (emulator == Emulator.Dolphin) {
                revertDolphinCfg(context, null, restore)
            } else {
                revertPpssppCfg(context, null, restore)
            }
            if (result.success) prefs.clearPatchState(emulator) else if (failure == null) failure = result
        }
        return failure
    }
}
