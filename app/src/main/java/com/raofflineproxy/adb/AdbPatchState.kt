package com.raofflineproxy.adb

import android.content.Context
import androidx.core.content.edit
import com.raofflineproxy.PrefsConstants
import com.raofflineproxy.ui.Emulator
import org.json.JSONArray
import org.json.JSONObject

internal data class AdbPatchState(
    val emulator: Emulator,
    val packageName: String,
    val proxyAddress: String,
    val hardcoreWasEnabled: Boolean,
    val gameSettings: List<AdbGameSettingsOverride> = emptyList(),
    val customPath: String? = null
) {
    fun coversProxy(currentProxyAddress: String): Boolean = proxyAddress == currentProxyAddress

    fun toJson(): String = JSONObject()
        .put("package", packageName)
        .put("proxy", proxyAddress)
        .put("hardcoreWasEnabled", hardcoreWasEnabled)
        .put("gameSettings", JSONArray().apply {
            gameSettings.forEach { put(JSONObject().put("file", it.fileName).put("original", it.originalValue)) }
        })
        .apply { customPath?.let { put("path", it) } }
        .toString()

    companion object {
        fun afterPatch(emulator: Emulator, previous: AdbPatchState?, result: AdbCfgResult, proxyAddress: String): AdbPatchState? {
            val pkg = result.packageName ?: return previous
            if (!result.success) return previous
            val samePackage = previous?.packageName == pkg
            val hardcoreWas = if (result.wasAlreadyPatched && samePackage) {
                previous.hardcoreWasEnabled
            } else {
                result.hardcoreWasEnabled
            }
            return AdbPatchState(emulator, pkg, proxyAddress, hardcoreWas, result.gameSettings, result.customPath)
        }

        fun fromJson(emulator: Emulator, raw: String): AdbPatchState? = runCatching {
            val json = JSONObject(raw)
            val pkg = json.getString("package")
            if (pkg !in emulator.packageCandidates) return null
            val games = json.optJSONArray("gameSettings") ?: JSONArray()
            val path = json.optString("path").takeIf { it.isNotEmpty() }
            if (path != null && (emulator != Emulator.Ppsspp || !isValidPpssppIniPath(path))) return null
            AdbPatchState(
                emulator = emulator,
                packageName = pkg,
                proxyAddress = json.getString("proxy"),
                hardcoreWasEnabled = json.optBoolean("hardcoreWasEnabled", false),
                gameSettings = (0 until games.length()).mapNotNull { index ->
                    val item = games.optJSONObject(index) ?: return@mapNotNull null
                    val file = item.optString("file").takeIf(::isValidGameSettingsName) ?: return@mapNotNull null
                    val original = item.optString("original").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    AdbGameSettingsOverride(file, original)
                },
                customPath = path
            )
        }.getOrNull()
    }
}

internal object AdbPatchStore {
    const val KEY_PAIRED_ONCE = "adb_paired_once"

    private fun key(emulator: Emulator) = "adb_patch_${emulator.prefsId}"

    private fun skippedKey(emulator: Emulator) = "adb_skipped_${emulator.prefsId}"

    private const val KEY_PPSSPP_FOLDER_PATHS = "adb_ppsspp_folder_paths"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PrefsConstants.PREFS_NAME, Context.MODE_PRIVATE)

    fun wasPaired(context: Context): Boolean = prefs(context).getBoolean(KEY_PAIRED_ONCE, false)

    fun markPaired(context: Context) {
        prefs(context).edit { putBoolean(KEY_PAIRED_ONCE, true) }
    }

    fun load(context: Context, emulator: Emulator): AdbPatchState? =
        prefs(context).getString(key(emulator), null)?.let { AdbPatchState.fromJson(emulator, it) }

    fun loadAll(context: Context): List<AdbPatchState> =
        AdbConfigFile.entries.mapNotNull { load(context, it.emulator) }

    fun ppssppFolderPaths(context: Context): List<String> =
        prefs(context).getString(KEY_PPSSPP_FOLDER_PATHS, null).orEmpty()
            .split('\n').filter(::isValidPpssppIniPath)

    fun savePpssppFolderPaths(context: Context, paths: List<String>) {
        prefs(context).edit { putString(KEY_PPSSPP_FOLDER_PATHS, paths.filter(::isValidPpssppIniPath).joinToString("\n")) }
    }

    fun isSkipped(context: Context, emulator: Emulator): Boolean =
        prefs(context).getBoolean(skippedKey(emulator), false)

    fun setSkipped(context: Context, emulator: Emulator, skipped: Boolean) {
        prefs(context).edit { if (skipped) putBoolean(skippedKey(emulator), true) else remove(skippedKey(emulator)) }
    }

    fun clearSkipped(context: Context) {
        prefs(context).edit { AdbConfigFile.entries.forEach { remove(skippedKey(it.emulator)) } }
    }

    fun save(context: Context, emulator: Emulator, state: AdbPatchState?) {
        prefs(context).edit {
            if (state == null) remove(key(emulator)) else putString(key(emulator), state.toJson())
        }
    }
}
