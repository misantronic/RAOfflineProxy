package com.raofflineproxy.ui

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import com.raofflineproxy.R
import com.raofflineproxy.proxyValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private const val TAG = "RAProxy/RetroArchOverride"
private const val RETROARCH_CONFIG_DIR = "/storage/emulated/0/RetroArch/config"
private const val MANIFEST_NAME = "retroarch_overrides.json"
private const val REMAPS_DIR = "remaps"
private const val HOST_KEY = "cheevos_custom_host"
private const val HARDCORE_KEY = "cheevos_hardcore_mode_enable"

private data class OverrideEntry(
    val path: String,
    val createdFile: Boolean,
    val createdDir: Boolean,
    val hostLine: String?,
    val hardcoreLine: String?
)

private data class OverrideState(val hosts: List<String>, val entries: List<OverrideEntry>)

/** Points RetroArch at the proxy through core override files, which it loads on top of
 *  retroarch.cfg for every game. The manifest remembers what to restore. */
internal class RetroArchOverrides(
    private val configDir: File,
    private val manifest: File,
    private val coreNames: List<String> = RETROARCH_POPULAR_CORES,
    private val write: (File, String) -> Unit = { file, content -> file.writeText(content) }
) {
    val isActive: Boolean get() = manifest.exists()

    fun apply(proxyAddress: String) {
        val state = loadState()
        val entries = state.entries.associateByTo(LinkedHashMap()) { it.path }
        val targets = targetFiles()
        targets.forEach { file -> entries.getOrPut(file.path) { snapshot(file, proxyAddress) } }

        // Saved before the first write, so an interrupted run can still be reverted.
        saveState(OverrideState((state.hosts + proxyAddress).distinct(), entries.values.toList()))

        targets.forEach { file ->
            val original = if (file.exists()) file.readText() else ""
            val patched = buildPatchedContent(original, proxyAddress)
                .let { if (original.isBlank()) it.trimStart() else it }
            if (patched != original) {
                file.parentFile?.mkdirs()
                write(file, patched)
            }
        }
    }

    fun revert() {
        if (!isActive) return
        val state = loadState()
        val failures = state.entries.mapNotNull { runCatching { restore(it) }.exceptionOrNull() } +
            listOfNotNull(runCatching { removeCopiedHosts(state.hosts) }.exceptionOrNull())
        failures.firstOrNull()?.let { throw it }
        manifest.delete()
    }

    fun isPatched(proxyAddress: String): Boolean =
        isActive && loadState().entries.any { entry ->
            val file = File(entry.path)
            file.exists() && isPatchedContent(file.readText(), proxyAddress)
        }

    private fun targetFiles(): List<File> {
        val existing = subDirectoryNames(configDir).filterNot { it == REMAPS_DIR }
        val remapped = subDirectoryNames(File(configDir, REMAPS_DIR))
        return (existing + remapped + coreNames)
            .distinctBy { it.lowercase() }
            .map { File(File(configDir, it), "$it.cfg") }
    }

    private fun subDirectoryNames(directory: File): List<String> =
        directory.listFiles()
            .orEmpty()
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .map { it.name }
            .sorted()

    private fun snapshot(file: File, proxyAddress: String): OverrideEntry {
        val content = if (file.exists()) file.readText() else null
        val leftover = content != null && isPatchedContent(content, proxyAddress)
        val previous = content.takeUnless { leftover }
        return OverrideEntry(
            path = file.path,
            createdFile = content == null,
            createdDir = file.parentFile?.isDirectory != true,
            hostLine = previous?.let { findLine(it, HOST_KEY) },
            hardcoreLine = previous?.let { findLine(it, HARDCORE_KEY) }
        )
    }

    private fun restore(entry: OverrideEntry) {
        val file = File(entry.path)
        if (file.exists()) {
            val current = file.readText()
            val restored = setLine(setLine(current, HOST_KEY, entry.hostLine), HARDCORE_KEY, entry.hardcoreLine)
            if (entry.createdFile && restored.isBlank()) {
                check(file.delete()) { "Could not delete ${file.path}" }
            } else if (restored != current) {
                write(file, restored)
            }
        }
        val parent = file.parentFile ?: return
        if (entry.createdDir && parent.list()?.isEmpty() == true) parent.delete()
    }

    /** "Save Core/Game Override" in RetroArch copies the active proxy host into the saved file. */
    private fun removeCopiedHosts(hosts: List<String>) {
        configDir.listFiles().orEmpty()
            .filter { it.isDirectory }
            .flatMap { directory -> directory.listFiles().orEmpty().filter { it.isFile && it.extension == "cfg" } }
            .forEach { file ->
                val content = file.readText()
                if (hosts.none { isPatchedContent(content, it) }) return@forEach
                val cleaned = setLine(setLine(content, HOST_KEY, null), HARDCORE_KEY, null)
                if (cleaned.isBlank()) file.delete() else write(file, cleaned)
            }
    }

    private fun lineRegex(key: String) = Regex("""^[ \t]*$key[ \t]*=.*(\r?\n|$)""", RegexOption.MULTILINE)

    private fun findLine(content: String, key: String): String? =
        lineRegex(key).find(content)?.value?.trimEnd('\r', '\n')

    private fun setLine(content: String, key: String, line: String?): String {
        val match = lineRegex(key).find(content)
        return when {
            match == null && line == null -> content
            match == null -> content.trimEnd() + "\n$line\n"
            line == null -> content.removeRange(match.range)
            else -> content.replaceRange(match.range, line + match.groupValues[1])
        }
    }

    private fun loadState(): OverrideState {
        if (!manifest.exists()) return OverrideState(emptyList(), emptyList())
        val json = JSONObject(manifest.readText())
        val hosts = json.getJSONArray("hosts")
        val entries = json.getJSONArray("entries")
        return OverrideState(
            hosts = List(hosts.length()) { hosts.getString(it) },
            entries = List(entries.length()) { index ->
                val entry = entries.getJSONObject(index)
                OverrideEntry(
                    path = entry.getString("path"),
                    createdFile = entry.getBoolean("createdFile"),
                    createdDir = entry.getBoolean("createdDir"),
                    hostLine = if (entry.has("hostLine")) entry.getString("hostLine") else null,
                    hardcoreLine = if (entry.has("hardcoreLine")) entry.getString("hardcoreLine") else null
                )
            }
        )
    }

    private fun saveState(state: OverrideState) {
        val entries = state.entries.map { entry ->
            JSONObject()
                .put("path", entry.path)
                .put("createdFile", entry.createdFile)
                .put("createdDir", entry.createdDir)
                .putOpt("hostLine", entry.hostLine)
                .putOpt("hardcoreLine", entry.hardcoreLine)
        }
        manifest.parentFile?.mkdirs()
        write(manifest, JSONObject().put("hosts", JSONArray(state.hosts)).put("entries", JSONArray(entries)).toString())
    }
}

internal enum class RetroArchFallback { None, AskForAllFiles, ConfigDirMissing, Overrides }

internal fun chooseRetroArchFallback(
    cfgNeedsGrant: Boolean,
    sdk: Int,
    hasAllFilesAccess: Boolean,
    askForAllFiles: Boolean,
    configDirExists: Boolean
): RetroArchFallback = when {
    !cfgNeedsGrant || sdk < Build.VERSION_CODES.R -> RetroArchFallback.None
    !hasAllFilesAccess -> if (askForAllFiles) RetroArchFallback.AskForAllFiles else RetroArchFallback.None
    !configDirExists -> RetroArchFallback.ConfigDirMissing
    else -> RetroArchFallback.Overrides
}

private val overrideLock = Any()

private fun retroArchOverrides(context: Context) = RetroArchOverrides(
    configDir = File(RETROARCH_CONFIG_DIR),
    manifest = File(context.filesDir, MANIFEST_NAME),
    write = ::writeFileAtomically
)

private fun canManageAllFiles(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

/** Patches retroarch.cfg, or uses core override files when retroarch.cfg is out of reach. */
fun patchRetroArch(context: Context, treeUri: Uri?, askForAllFiles: Boolean = true): ConfigPatchResult {
    val cfgResult = patchRetroArchCfg(context, treeUri)
    val fallback = chooseRetroArchFallback(
        cfgNeedsGrant = cfgResult.needsSafGrant,
        sdk = Build.VERSION.SDK_INT,
        hasAllFilesAccess = canManageAllFiles(),
        askForAllFiles = askForAllFiles,
        configDirExists = File(RETROARCH_CONFIG_DIR).isDirectory
    )
    Log.i(TAG, "patch: cfgSuccess=${cfgResult.success} fallback=$fallback")

    return when (fallback) {
        RetroArchFallback.None -> cfgResult.also { if (it.success) removeLeftoverOverrides(context) }
        RetroArchFallback.AskForAllFiles -> ConfigPatchResult(
            success = false,
            message = context.getString(R.string.retroarch_all_files_access_message),
            needsAllFilesAccess = true
        )
        RetroArchFallback.ConfigDirMissing -> cfgResult.copy(overrideDirMissing = true)
        RetroArchFallback.Overrides -> applyRetroArchOverrides(context)
    }
}

fun revertRetroArch(context: Context, treeUri: Uri?, restoreHardcore: Boolean = false): ConfigPatchResult =
    if (retroArchOverrides(context).isActive) {
        revertRetroArchOverrides(context)
    } else {
        revertRetroArchCfg(context, treeUri, restoreHardcore)
    }

internal fun checkRetroArchOverridesPatched(context: Context): Boolean =
    synchronized(overrideLock) {
        runCatching { retroArchOverrides(context).isPatched(proxyValue(context)) }.getOrDefault(false)
    }

private fun applyRetroArchOverrides(context: Context): ConfigPatchResult = synchronized(overrideLock) {
    val overrides = retroArchOverrides(context)
    try {
        overrides.apply(proxyValue(context))
        ConfigPatchResult(success = true, message = context.getString(R.string.retroarch_override_success))
    } catch (e: Exception) {
        Log.w(TAG, "apply: ${e.message}", e)
        runCatching { overrides.revert() }
        ConfigPatchResult(success = false, message = context.getString(R.string.retroarch_override_error, e.message))
    }
}

private fun revertRetroArchOverrides(context: Context): ConfigPatchResult = synchronized(overrideLock) {
    if (!canManageAllFiles()) {
        return@synchronized ConfigPatchResult(
            success = false,
            message = context.getString(R.string.retroarch_override_needs_all_files),
            needsAllFilesAccess = true
        )
    }
    try {
        retroArchOverrides(context).revert()
        ConfigPatchResult(success = true, message = context.getString(R.string.retroarch_override_reverted))
    } catch (e: Exception) {
        Log.w(TAG, "revert: ${e.message}", e)
        ConfigPatchResult(success = false, message = context.getString(R.string.retroarch_override_error, e.message))
    }
}

private fun removeLeftoverOverrides(context: Context) {
    if (retroArchOverrides(context).isActive) revertRetroArchOverrides(context)
}
