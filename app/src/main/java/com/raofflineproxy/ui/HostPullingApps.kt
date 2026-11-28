package com.raofflineproxy.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle

/**
 * Marker an emulator declares in its manifest when it asks the proxy for its host itself, through the automation API's
 * `status` (see docs/automation-api.md). Such an app needs no config patched or reverted.
 */
internal const val PULLS_AUTOMATION_API_META_DATA = "com.raofflineproxy.PULLS_AUTOMATION_API"

/**
 * Apps that only pull the host, with no emulator of their own in [Emulator]. Like Argosy, an installed one is reason
 * enough to start the proxy, but only while it still declares [PULLS_AUTOMATION_API_META_DATA]. Each needs a
 * `<package>` entry in the manifest's `<queries>` too.
 */
internal val HOST_PULLING_PACKAGES = listOf(
    "com.pokedaisy.app", // PokeDaisy, https://pokedaisy.com
)

internal fun isHostPullingAppInstalled(context: Context): Boolean =
    HOST_PULLING_PACKAGES.any { packageName -> pullsAutomationApi(context, packageName) }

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
