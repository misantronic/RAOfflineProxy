package com.raofflineproxy.adb

import com.raofflineproxy.proxy.LoginCredentials
import com.raofflineproxy.service.CasualStart
import com.raofflineproxy.ui.Emulator
import com.raofflineproxy.ui.buildPatchedContent
import com.raofflineproxy.ui.buildPatchedDolphinContent
import com.raofflineproxy.ui.buildPatchedDolphinGameSettingsContent
import com.raofflineproxy.ui.buildPatchedPpssppContent
import com.raofflineproxy.ui.buildRevertedContent
import com.raofflineproxy.ui.buildRevertedDolphinContent
import com.raofflineproxy.ui.buildRevertedDolphinGameSettingsContent
import com.raofflineproxy.ui.buildRevertedPpssppContent
import com.raofflineproxy.ui.detectDolphinHardcoreEnabled
import com.raofflineproxy.ui.detectHardcoreEnabled
import com.raofflineproxy.ui.detectPpssppHardcoreEnabled
import com.raofflineproxy.ui.isDolphinPatchedContent
import com.raofflineproxy.ui.isPatchedContent
import com.raofflineproxy.ui.isPpssppPatchedContent

internal const val MAX_CFG_BYTES = 2 * 1024 * 1024

internal enum class AdbCfgOutcome {
    Changed,
    AlreadyDone,
    EmulatorRunning,
    CfgNotFound,
    CommandFailed,
    VerifyFailed
}

internal data class AdbCfgResult(
    val outcome: AdbCfgOutcome,
    val packageName: String? = null,
    val hardcoreWasEnabled: Boolean = false,
    val wasAlreadyPatched: Boolean = false,
    val failedStep: String? = null,
    val gameSettings: List<AdbGameSettingsOverride> = emptyList(),
    val customPath: String? = null
) {
    val success: Boolean get() = outcome == AdbCfgOutcome.Changed || outcome == AdbCfgOutcome.AlreadyDone
}

internal data class AdbGameSettingsOverride(val fileName: String, val originalValue: String)

internal class AdbConfigPatcher(
    private val shell: RestrictedAdbShell,
    private val forceCasual: Boolean = CasualStart.isForced
) {

    fun findConfig(file: AdbConfigFile, preferredOrder: List<String>): AdbFileTarget? {
        val allowed = file.emulator.packageCandidates
        return (preferredOrder + allowed).distinct()
            .filter { it in allowed }
            .map { AdbFileTarget.config(file, it) }
            .firstOrNull(::exists)
    }

    fun findPpssppConfig(
        preferredOrder: List<String>,
        knownPaths: List<String>
    ): Pair<AdbFileTarget?, String?> {
        val allowed = Emulator.Ppsspp.packageCandidates
        val pkg = (preferredOrder + allowed).distinct().firstOrNull { it in allowed } ?: return null to "package"
        knownPaths.filter(::isValidPpssppIniPath).distinct().forEach { path ->
            val target = AdbFileTarget.ppsspp(pkg, path)
            if (exists(target)) return target to null
        }
        findConfig(AdbConfigFile.Ppsspp, preferredOrder)?.let { return it to null }
        val search = shell.run(AdbFileCommand.FindPpssppIni, null)
        if (!search.ok) return null to "search"
        val found = parsePpssppSearchResults(search.stdout.toString(Charsets.UTF_8))
        return when (found.size) {
            1 -> AdbFileTarget.ppsspp(pkg, found.single()) to null
            0 -> null to "none"
            else -> null to "several"
        }
    }

    fun patch(
        emulator: Emulator,
        preferredOrder: List<String>,
        proxyAddress: String,
        credentials: LoginCredentials?,
        previous: AdbPatchState?,
        knownPaths: List<String> = emptyList()
    ): AdbCfgResult {
        val file = AdbConfigFile.of(emulator) ?: return AdbCfgResult(AdbCfgOutcome.CfgNotFound)
        val target = if (file == AdbConfigFile.Ppsspp) {
            val paths = knownPaths + listOfNotNull(previous?.customPath)
            val (found, reason) = findPpssppConfig(preferredOrder, paths)
            found ?: return AdbCfgResult(AdbCfgOutcome.CfgNotFound, failedStep = reason)
        } else {
            findConfig(file, preferredOrder) ?: return AdbCfgResult(AdbCfgOutcome.CfgNotFound)
        }
        var hardcoreWas = false
        var alreadyPatched = false
        val result = transform(target) { original ->
            hardcoreWas = forceCasual && detectHardcore(file, original)
            alreadyPatched = isPatched(file, original, proxyAddress)
            patchContent(file, original, proxyAddress, credentials)
        }.copy(
            hardcoreWasEnabled = hardcoreWas,
            wasAlreadyPatched = alreadyPatched,
            customPath = target.path.takeIf { target.isCustomPath }
        )
        if (!result.success || file != AdbConfigFile.Dolphin) return result

        val previousGameSettings = previous?.takeIf { it.packageName == target.packageName }?.gameSettings.orEmpty()
        if (!forceCasual) return result.copy(gameSettings = previousGameSettings)
        val gameSettings = patchDolphinGameSettings(target.packageName, previousGameSettings)
        if (gameSettings != null) return result.copy(gameSettings = gameSettings)

        if (result.outcome == AdbCfgOutcome.Changed) {
            transform(target) { buildRevertedDolphinContent(it, hardcoreWas) }
        }
        return AdbCfgResult(AdbCfgOutcome.CommandFailed, target.packageName, failedStep = "game settings")
    }

    fun revert(state: AdbPatchState): AdbCfgResult {
        val file = AdbConfigFile.of(state.emulator) ?: return AdbCfgResult(AdbCfgOutcome.CfgNotFound)
        val target = state.customPath?.let { AdbFileTarget.ppsspp(state.packageName, it) }
            ?: AdbFileTarget.config(file, state.packageName)
        if (!exists(target)) return AdbCfgResult(AdbCfgOutcome.CfgNotFound, state.packageName)
        val result = transform(target) { revertContent(file, it, state.hardcoreWasEnabled) }
        if (!result.success) return result.copy(gameSettings = state.gameSettings)
        val remaining = state.gameSettings.filterNot { override ->
            val gameTarget = AdbFileTarget.dolphinGameSettings(state.packageName, override.fileName)
            !exists(gameTarget) || transform(gameTarget) {
                buildRevertedDolphinGameSettingsContent(it, override.originalValue) ?: it
            }.success
        }
        if (remaining.isNotEmpty()) {
            return AdbCfgResult(AdbCfgOutcome.CommandFailed, state.packageName, failedStep = "game settings", gameSettings = remaining)
        }
        return result
    }

    private fun patchDolphinGameSettings(
        packageName: String,
        previous: List<AdbGameSettingsOverride>
    ): List<AdbGameSettingsOverride>? {
        val listing = shell.run(AdbFileCommand.FindDolphinHardcoreGameSettings(packageName), null)
        if (!listing.ok) return null
        val names = parseDolphinGameSettingsListing(packageName, listing.stdout.toString(Charsets.UTF_8))
        val changed = mutableListOf<AdbGameSettingsOverride>()
        for (name in names) {
            val target = AdbFileTarget.dolphinGameSettings(packageName, name)
            var originalValue: String? = null
            val result = transform(target) { content ->
                val update = buildPatchedDolphinGameSettingsContent(content)
                originalValue = update?.originalValue
                update?.content ?: content
            }
            if (!result.success) {
                changed.forEach { override ->
                    transform(AdbFileTarget.dolphinGameSettings(packageName, override.fileName)) {
                        buildRevertedDolphinGameSettingsContent(it, override.originalValue) ?: it
                    }
                }
                return null
            }
            originalValue?.takeIf { result.outcome == AdbCfgOutcome.Changed }?.let {
                changed += AdbGameSettingsOverride(name, it)
            }
        }
        val changedNames = changed.map { it.fileName }.toSet()
        return previous.filter { it.fileName !in changedNames } + changed
    }

    private fun transform(target: AdbFileTarget, transform: (String) -> String): AdbCfgResult {
        val pkg = target.packageName
        if (isRunning(target)) return AdbCfgResult(AdbCfgOutcome.EmulatorRunning, pkg)

        val read = shell.run(AdbFileCommand.Read(target), null)
        if (!read.ok) return failed(pkg, "read")
        val original = read.stdout.toString(Charsets.UTF_8)
        val updated = transform(original)
        if (updated == original) return AdbCfgResult(AdbCfgOutcome.AlreadyDone, pkg)

        if (target.backupPath != null && !shell.run(AdbFileCommand.EnsureBackup(target), null).ok) {
            return failed(pkg, "backup")
        }
        if (isRunning(target)) return AdbCfgResult(AdbCfgOutcome.EmulatorRunning, pkg)

        val bytes = updated.toByteArray(Charsets.UTF_8)
        if (!shell.run(AdbFileCommand.WriteTemp(target), bytes).ok) {
            shell.run(AdbFileCommand.RemoveTemp(target), null)
            return failed(pkg, "write")
        }
        val temp = shell.run(AdbFileCommand.ReadTemp(target), null)
        if (!temp.ok || !temp.stdout.contentEquals(bytes)) {
            shell.run(AdbFileCommand.RemoveTemp(target), null)
            return AdbCfgResult(AdbCfgOutcome.VerifyFailed, pkg, failedStep = "temp")
        }
        if (!shell.run(AdbFileCommand.CommitTemp(target), null).ok) return failed(pkg, "commit")

        val check = shell.run(AdbFileCommand.Read(target), null)
        if (!check.ok || !check.stdout.contentEquals(bytes)) {
            return AdbCfgResult(AdbCfgOutcome.VerifyFailed, pkg, failedStep = "verify")
        }
        return AdbCfgResult(AdbCfgOutcome.Changed, pkg)
    }

    private fun exists(target: AdbFileTarget): Boolean = shell.run(AdbFileCommand.Exists(target), null).ok

    private fun isRunning(target: AdbFileTarget): Boolean = shell.run(AdbFileCommand.IsRunning(target), null).ok

    private fun failed(pkg: String, step: String) = AdbCfgResult(AdbCfgOutcome.CommandFailed, pkg, failedStep = step)

    private fun detectHardcore(file: AdbConfigFile, content: String): Boolean = when (file) {
        AdbConfigFile.RetroArch -> detectHardcoreEnabled(content)
        AdbConfigFile.Dolphin -> detectDolphinHardcoreEnabled(content)
        AdbConfigFile.Ppsspp -> detectPpssppHardcoreEnabled(content)
    }

    private fun isPatched(file: AdbConfigFile, content: String, proxyAddress: String): Boolean = when (file) {
        AdbConfigFile.RetroArch -> isPatchedContent(content, proxyAddress)
        AdbConfigFile.Dolphin -> isDolphinPatchedContent(content, proxyAddress)
        AdbConfigFile.Ppsspp -> isPpssppPatchedContent(content, proxyAddress)
    }

    private fun patchContent(
        file: AdbConfigFile,
        content: String,
        proxyAddress: String,
        credentials: LoginCredentials?
    ): String = when (file) {
        AdbConfigFile.RetroArch -> buildPatchedContent(content, proxyAddress, forceCasual)
        AdbConfigFile.Dolphin -> buildPatchedDolphinContent(content, proxyAddress, credentials, forceCasual)
        AdbConfigFile.Ppsspp -> buildPatchedPpssppContent(content, proxyAddress, forceCasual)
    }

    private fun revertContent(file: AdbConfigFile, content: String, restoreHardcore: Boolean): String = when (file) {
        AdbConfigFile.RetroArch -> buildRevertedContent(content, restoreHardcore)
        AdbConfigFile.Dolphin -> buildRevertedDolphinContent(content, restoreHardcore)
        AdbConfigFile.Ppsspp -> buildRevertedPpssppContent(content, restoreHardcore)
    }
}
