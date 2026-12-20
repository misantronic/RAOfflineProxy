package com.raofflineproxy.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.annotation.StringRes
import com.raofflineproxy.R

/**
 * Marker an emulator declares in its manifest when it asks the proxy for its host itself, through the automation API's
 * `status` (see docs/automation-api.md). Such an app needs no config patched or reverted.
 */
internal const val PULLS_AUTOMATION_API_META_DATA = "com.raofflineproxy.PULLS_AUTOMATION_API"

/** An app that only pulls the host: its package and the label its read-only row shows in the emulator list. */
data class HostPullingApp(val packageName: String, @StringRes val labelRes: Int)

/**
 * Apps that only pull the host, with no emulator of their own in [Emulator]. Like Argosy, an installed one is reason
 * enough to start the proxy, but only while it still declares [PULLS_AUTOMATION_API_META_DATA]. Home lists them as
 * read-only rows: the proxy can't stop such an app from asking for the host, so there's nothing to toggle. Each needs a
 * `<package>` entry in the manifest's `<queries>` too.
 */
internal val HOST_PULLING_APPS = listOf(
    HostPullingApp("com.pokedaisy.app", R.string.host_pulling_pokedaisy), // https://pokedaisy.com
    HostPullingApp("io.github.mamesj.pokemonds", R.string.host_pulling_fulldex), // https://fulldex.co.uk
)

/** The [HOST_PULLING_APPS] installed now that still declare the marker. */
internal fun installedHostPullingApps(context: Context): List<HostPullingApp> =
    HOST_PULLING_APPS.filter { app -> pullsAutomationApi(context, app.packageName) }

internal fun pullsAutomationApi(context: Context, packageName: String): Boolean =
    runCatching { applicationMetaData(context, packageName)?.getBoolean(PULLS_AUTOMATION_API_META_DATA) }
        .getOrNull() == true

internal fun applicationMetaData(context: Context, packageName: String): Bundle? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager
            .getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
            .metaData
    } else {
        @Suppress("DEPRECATION")
        context.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA).metaData
    }
