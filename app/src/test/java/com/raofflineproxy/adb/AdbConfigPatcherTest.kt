package com.raofflineproxy.adb

import com.raofflineproxy.proxy.LoginCredentials
import com.raofflineproxy.ui.Emulator
import com.raofflineproxy.ui.isDolphinPatchedContent
import com.raofflineproxy.ui.isPatchedContent
import com.raofflineproxy.ui.isPpssppPatchedContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun gameSettingsDir(pkg: String) = "/storage/emulated/0/Android/data/$pkg/files/GameSettings"

class AdbConfigPatcherTest {

    private val proxy = "127.0.0.1:8080"
    private val cfg = "video_driver = \"vulkan\"\ncheevos_custom_host = \"\"\ncheevos_hardcore_mode_enable = \"true\"\ncheevos_token = \"secret\"\n"
    private val dolphinIni = "[Achievements]\nEnabled = True\nHostUrl = \nHardcoreEnabled = True\nUsername = player\nApiToken = secret\n"
    private val ppssppIni = "[General]\nLanguage = en_US\n[Achievements]\nAchievementsEnable = True\nAchievementsHost = \nAchievementsChallengeMode = True\n"
    private val gameHardcore = "[Achievements.Achievements]\nHardcoreEnabled = True\n"
    private val gameOther = "[Video_Settings]\nInternalResolution = 2\n"

    private class FakeDevice(
        val files: MutableMap<String, ByteArray> = mutableMapOf(),
        val running: MutableSet<String> = mutableSetOf(),
        var failOn: (AdbFileCommand) -> Boolean = { false },
        var corruptTemp: Boolean = false,
        var extraListing: List<String> = emptyList()
    ) : RestrictedAdbShell {
        val log = mutableListOf<AdbFileCommand>()

        override fun run(command: AdbFileCommand, stdin: ByteArray?): ShellResult {
            log += command
            if (failOn(command)) return result(1)
            return when (command) {
                is AdbFileCommand.IsRunning -> result(if (command.target.packageName in running) 0 else 1)
                is AdbFileCommand.Exists -> result(if (command.target.path in files) 0 else 1)
                is AdbFileCommand.EnsureBackup -> {
                    files.getOrPut(requireNotNull(command.target.backupPath)) { files.getValue(command.target.path) }
                    result(0)
                }
                is AdbFileCommand.Read -> files[command.target.path]?.let { result(0, it) } ?: result(1)
                is AdbFileCommand.WriteTemp -> {
                    val data = requireNotNull(stdin)
                    files[command.target.tempPath] = if (corruptTemp) data.copyOf(data.size / 2) else data
                    result(0)
                }
                is AdbFileCommand.ReadTemp -> files[command.target.tempPath]?.let { result(0, it) } ?: result(1)
                is AdbFileCommand.CommitTemp -> {
                    files[command.target.path] = files.remove(command.target.tempPath) ?: return result(1)
                    result(0)
                }
                is AdbFileCommand.RemoveTemp -> {
                    files.remove(command.target.tempPath)
                    result(0)
                }
                is AdbFileCommand.StartHelper,
                AdbFileCommand.GrantSecureSettings,
                AdbFileCommand.RevokeSecureSettings,
                AdbFileCommand.TurnOffWirelessDebugging -> result(1)
                is AdbFileCommand.FindDolphinHardcoreGameSettings -> {
                    val prefix = gameSettingsDir(command.packageName) + "/"
                    val hardcore = Regex("""(?im)^\s*HardcoreEnabled\s*=\s*true""")
                    val paths = files.filter { (path, bytes) ->
                        path.startsWith(prefix) && hardcore.containsMatchIn(bytes.toString(Charsets.UTF_8))
                    }.keys + extraListing.map { prefix + it }
                    result(0, paths.joinToString("\n").toByteArray())
                }
                AdbFileCommand.FindPpssppIni -> {
                    val paths = files.keys.filter { it.endsWith("/PSP/SYSTEM/ppsspp.ini") && "/Android/" !in it }
                    result(0, paths.joinToString("\n").toByteArray())
                }
            }
        }

        fun text(path: String) = files.getValue(path).toString(Charsets.UTF_8)

        private fun result(code: Int, out: ByteArray = ByteArray(0)) = ShellResult(code, out, "")
    }

    private fun config(emulator: Emulator, pkg: String) = AdbFileTarget.config(requireNotNull(AdbConfigFile.of(emulator)), pkg)

    private fun patch(device: FakeDevice, emulator: Emulator, preferred: List<String>, previous: AdbPatchState? = null, forceCasual: Boolean = true) =
        AdbConfigPatcher(device, forceCasual).patch(emulator, preferred, proxy, null, previous)

    @Test
    fun patchWritesHostDisablesHardcoreAndKeepsBackup() {
        val target = config(Emulator.RetroArch, "com.retroarch")
        val device = FakeDevice(mutableMapOf(target.path to cfg.toByteArray()))
        val result = patch(device, Emulator.RetroArch, listOf("com.retroarch"))

        assertEquals(AdbCfgOutcome.Changed, result.outcome)
        assertEquals("com.retroarch", result.packageName)
        assertTrue(result.hardcoreWasEnabled)
        val written = device.text(target.path)
        assertTrue(isPatchedContent(written, proxy))
        assertTrue(written.contains("cheevos_hardcore_mode_enable = \"false\""))
        assertTrue(written.contains("cheevos_token = \"secret\""))
        assertEquals(cfg, device.text(requireNotNull(target.backupPath)))
        assertFalse(device.files.containsKey(target.tempPath))
    }

    @Test
    fun patchPrefersInstalledPackageButFallsBackToExistingCfg() {
        val device = FakeDevice(mutableMapOf(config(Emulator.RetroArch, "com.retroarch").path to cfg.toByteArray()))
        val result = patch(device, Emulator.RetroArch, listOf("com.retroarch.aarch64"))
        assertEquals("com.retroarch", result.packageName)
    }

    @Test
    fun patchRefusesWhileEmulatorRuns() {
        val pkg = "com.retroarch.aarch64"
        val target = config(Emulator.RetroArch, pkg)
        val device = FakeDevice(mutableMapOf(target.path to cfg.toByteArray()), running = mutableSetOf(pkg))
        val result = patch(device, Emulator.RetroArch, listOf(pkg))
        assertEquals(AdbCfgOutcome.EmulatorRunning, result.outcome)
        assertEquals(cfg, device.text(target.path))
        assertTrue(device.log.none { it is AdbFileCommand.WriteTemp })
    }

    @Test
    fun patchWithoutCfgReportsNotFound() {
        val result = patch(FakeDevice(), Emulator.RetroArch, Emulator.RetroArch.packageCandidates)
        assertEquals(AdbCfgOutcome.CfgNotFound, result.outcome)
        assertNull(result.packageName)
    }

    @Test
    fun corruptTempIsRemovedAndCfgStaysUntouched() {
        val pkg = "com.retroarch.aarch64"
        val target = config(Emulator.RetroArch, pkg)
        val device = FakeDevice(mutableMapOf(target.path to cfg.toByteArray()), corruptTemp = true)
        val result = patch(device, Emulator.RetroArch, listOf(pkg))
        assertEquals(AdbCfgOutcome.VerifyFailed, result.outcome)
        assertEquals(cfg, device.text(target.path))
        assertFalse(device.files.containsKey(target.tempPath))
    }

    @Test
    fun failedBackupStopsBeforeWriting() {
        val pkg = "com.retroarch.aarch64"
        val device = FakeDevice(
            mutableMapOf(config(Emulator.RetroArch, pkg).path to cfg.toByteArray()),
            failOn = { it is AdbFileCommand.EnsureBackup }
        )
        val result = patch(device, Emulator.RetroArch, listOf(pkg))
        assertEquals(AdbCfgOutcome.CommandFailed, result.outcome)
        assertEquals("backup", result.failedStep)
        assertTrue(device.log.none { it is AdbFileCommand.WriteTemp })
    }

    @Test
    fun secondPatchIsNoOpAndRemembersItWasPatched() {
        val pkg = "com.retroarch.aarch64"
        val device = FakeDevice(mutableMapOf(config(Emulator.RetroArch, pkg).path to cfg.toByteArray()))
        patch(device, Emulator.RetroArch, listOf(pkg))
        val second = patch(device, Emulator.RetroArch, listOf(pkg))
        assertEquals(AdbCfgOutcome.AlreadyDone, second.outcome)
        assertTrue(second.wasAlreadyPatched)
        assertFalse(second.hardcoreWasEnabled)
    }

    @Test
    fun revertClearsHostAndRestoresHardcore() {
        val pkg = "com.retroarch.aarch64"
        val target = config(Emulator.RetroArch, pkg)
        val device = FakeDevice(mutableMapOf(target.path to cfg.toByteArray()))
        patch(device, Emulator.RetroArch, listOf(pkg))
        val result = AdbConfigPatcher(device).revert(AdbPatchState(Emulator.RetroArch, pkg, proxy, hardcoreWasEnabled = true))
        assertEquals(AdbCfgOutcome.Changed, result.outcome)
        assertEquals(cfg, device.text(target.path))
    }

    @Test
    fun ppssppPatchUsesDefaultMemstickPath() {
        val pkg = "org.ppsspp.ppsspp"
        val target = config(Emulator.Ppsspp, pkg)
        assertEquals("/storage/emulated/0/Android/data/$pkg/files/PSP/SYSTEM/ppsspp.ini", target.path)
        assertEquals("/storage/emulated/0/Android/data/$pkg/files/PSP/SYSTEM/ppsspp.raofflineproxy.ini", target.backupPath)
        val device = FakeDevice(mutableMapOf(target.path to ppssppIni.toByteArray()))

        val result = patch(device, Emulator.Ppsspp, listOf(pkg))

        assertEquals(AdbCfgOutcome.Changed, result.outcome)
        assertTrue(result.hardcoreWasEnabled)
        val written = device.text(target.path)
        assertTrue(isPpssppPatchedContent(written, proxy))
        assertTrue(written.contains("AchievementsChallengeMode = False"))
        AdbConfigPatcher(device).revert(AdbPatchState(Emulator.Ppsspp, pkg, proxy, hardcoreWasEnabled = true))
        assertTrue(device.text(target.path).contains("AchievementsChallengeMode = True"))
        assertFalse(isPpssppPatchedContent(device.text(target.path), proxy))
    }

    @Test
    fun ppssppSearchFindsCustomFolderAndRevertUsesIt() {
        val pkg = "org.ppsspp.ppsspp"
        val custom = "/storage/3432-3530/Saves/psp/PSP/SYSTEM/ppsspp.ini"
        val device = FakeDevice(mutableMapOf(custom to ppssppIni.toByteArray()))

        val result = patch(device, Emulator.Ppsspp, listOf(pkg))

        assertEquals(AdbCfgOutcome.Changed, result.outcome)
        assertEquals(custom, result.customPath)
        assertTrue(isPpssppPatchedContent(device.text(custom), proxy))
        assertTrue("/storage/3432-3530/Saves/psp/PSP/SYSTEM/ppsspp.raofflineproxy.ini" in device.files)
        val state = requireNotNull(AdbPatchState.afterPatch(Emulator.Ppsspp, null, result, proxy))
        assertEquals(custom, state.customPath)

        device.log.clear()
        val again = patch(device, Emulator.Ppsspp, listOf(pkg), state)
        assertEquals(AdbCfgOutcome.AlreadyDone, again.outcome)
        assertTrue(device.log.none { it == AdbFileCommand.FindPpssppIni })

        assertTrue(AdbConfigPatcher(device).revert(state).success)
        assertFalse(isPpssppPatchedContent(device.text(custom), proxy))
    }

    @Test
    fun ppssppSearchWithSeveralResultsChangesNothing() {
        val first = "/storage/emulated/0/PSP/SYSTEM/ppsspp.ini"
        val second = "/storage/3432-3530/psp/PSP/SYSTEM/ppsspp.ini"
        val device = FakeDevice(mutableMapOf(first to ppssppIni.toByteArray(), second to ppssppIni.toByteArray()))

        val result = patch(device, Emulator.Ppsspp, listOf("org.ppsspp.ppsspp"))

        assertEquals(AdbCfgOutcome.CfgNotFound, result.outcome)
        assertEquals("several", result.failedStep)
        assertTrue(device.log.none { it is AdbFileCommand.WriteTemp })
    }

    @Test
    fun pickedPpssppFolderWinsOverDefaultAndSkipsSearch() {
        val pkg = "org.ppsspp.ppsspp"
        val picked = "/storage/3432-3530/psp/PSP/SYSTEM/ppsspp.ini"
        val default = config(Emulator.Ppsspp, pkg).path
        val device = FakeDevice(mutableMapOf(picked to ppssppIni.toByteArray(), default to ppssppIni.toByteArray()))

        val result = AdbConfigPatcher(device).patch(Emulator.Ppsspp, listOf(pkg), proxy, null, null, listOf(picked))

        assertEquals(picked, result.customPath)
        assertTrue(isPpssppPatchedContent(device.text(picked), proxy))
        assertFalse(isPpssppPatchedContent(device.text(default), proxy))
        assertTrue(device.log.none { it == AdbFileCommand.FindPpssppIni })
    }

    @Test
    fun ppssppWithoutAnyIniReportsNone() {
        val result = patch(FakeDevice(), Emulator.Ppsspp, listOf("org.ppsspp.ppsspp"))
        assertEquals(AdbCfgOutcome.CfgNotFound, result.outcome)
        assertEquals("none", result.failedStep)
    }

    @Test
    fun dolphinPatchTurnsOffPerGameHardcoreAndRevertRestoresIt() {
        val pkg = "org.dolphinemu.dolphinemu"
        val target = config(Emulator.Dolphin, pkg)
        val dir = gameSettingsDir(pkg)
        val device = FakeDevice(
            mutableMapOf(
                target.path to dolphinIni.toByteArray(),
                "$dir/GALE01.ini" to gameHardcore.toByteArray(),
                "$dir/GZLE01.ini" to gameOther.toByteArray()
            ),
            extraListing = listOf("../escape.ini", "notes.txt")
        )

        val result = patch(device, Emulator.Dolphin, listOf(pkg))

        assertEquals(AdbCfgOutcome.Changed, result.outcome)
        assertTrue(result.hardcoreWasEnabled)
        assertEquals(listOf(AdbGameSettingsOverride("GALE01.ini", "True")), result.gameSettings)
        assertTrue(isDolphinPatchedContent(device.text(target.path), proxy))
        assertTrue(device.text("$dir/GALE01.ini").contains("HardcoreEnabled = false"))
        assertEquals(gameOther, device.text("$dir/GZLE01.ini"))
        assertTrue(device.log.none { it is AdbFileCommand.EnsureBackup && it.target.path.startsWith(dir) })

        val state = AdbPatchState.afterPatch(Emulator.Dolphin, null, result, proxy)!!
        val reverted = AdbConfigPatcher(device).revert(state)
        assertTrue(reverted.success)
        assertEquals(gameHardcore, device.text("$dir/GALE01.ini"))
        assertFalse(isDolphinPatchedContent(device.text(target.path), proxy))
        assertTrue(device.text(target.path).contains("HardcoreEnabled = True"))
    }

    @Test
    fun patchLeavesHardcoreAloneWhenStartedOnline() {
        val pkg = "org.dolphinemu.dolphinemu"
        val target = config(Emulator.Dolphin, pkg)
        val game = AdbFileTarget.dolphinGameSettings(pkg, "GALE01.ini")
        val device = FakeDevice(mutableMapOf(target.path to dolphinIni.toByteArray(), game.path to gameHardcore.toByteArray()))
        val result = patch(device, Emulator.Dolphin, listOf(pkg), forceCasual = false)

        assertTrue(result.success)
        assertFalse(result.hardcoreWasEnabled)
        assertTrue(device.text(target.path).contains("HostUrl = $proxy"))
        assertTrue(device.text(target.path).contains("HardcoreEnabled = True"))
        assertEquals(gameHardcore, device.text(game.path))
    }

    @Test
    fun dolphinRepatchRestoresWipedCredentials() {
        val pkg = "org.dolphinemu.dolphinemu"
        val target = config(Emulator.Dolphin, pkg)
        val device = FakeDevice(mutableMapOf(target.path to "[Achievements]\nHostUrl = $proxy\nApiToken = \n".toByteArray()))
        AdbConfigPatcher(device).patch(Emulator.Dolphin, listOf(pkg), proxy, LoginCredentials("player", "tok"), null)
        val written = device.text(target.path)
        assertTrue(written.contains("Username = player"))
        assertTrue(written.contains("ApiToken = tok"))
    }

    @Test
    fun dolphinGameSettingsFailureRollsBackEverything() {
        val pkg = "org.dolphinemu.dolphinemu"
        val target = config(Emulator.Dolphin, pkg)
        val dir = gameSettingsDir(pkg)
        val device = FakeDevice(
            mutableMapOf(
                target.path to dolphinIni.toByteArray(),
                "$dir/GALE01.ini" to gameHardcore.toByteArray(),
                "$dir/GZLE01.ini" to gameHardcore.toByteArray()
            )
        )
        device.failOn = { it is AdbFileCommand.CommitTemp && it.target.path == "$dir/GZLE01.ini" }

        val result = patch(device, Emulator.Dolphin, listOf(pkg))

        assertFalse(result.success)
        assertEquals("game settings", result.failedStep)
        assertEquals(gameHardcore, device.text("$dir/GALE01.ini"))
        assertFalse(isDolphinPatchedContent(device.text(target.path), proxy))
        assertTrue(device.text(target.path).contains("HardcoreEnabled = True"))
    }

    @Test
    fun dolphinRepatchKeepsEarlierGameOverrides() {
        val pkg = "org.dolphinemu.dolphinemu"
        val dir = gameSettingsDir(pkg)
        val device = FakeDevice(
            mutableMapOf(
                config(Emulator.Dolphin, pkg).path to dolphinIni.toByteArray(),
                "$dir/GALE01.ini" to gameHardcore.toByteArray()
            )
        )
        val first = patch(device, Emulator.Dolphin, listOf(pkg))
        val state = AdbPatchState.afterPatch(Emulator.Dolphin, null, first, proxy)
        val second = patch(device, Emulator.Dolphin, listOf(pkg), state)
        assertEquals(listOf(AdbGameSettingsOverride("GALE01.ini", "True")), second.gameSettings)
        assertEquals(state, AdbPatchState.afterPatch(Emulator.Dolphin, state, second, proxy))
    }

    @Test(expected = IllegalArgumentException::class)
    fun revertRejectsUnknownPackage() {
        AdbConfigPatcher(FakeDevice()).revert(AdbPatchState(Emulator.RetroArch, "com.example.other", proxy, false))
    }

    @Test
    fun afterPatchKeepsOriginalHardcoreFlagWhenAlreadyPatched() {
        val previous = AdbPatchState(Emulator.RetroArch, "com.retroarch", proxy, hardcoreWasEnabled = true)
        val result = AdbCfgResult(AdbCfgOutcome.AlreadyDone, "com.retroarch", hardcoreWasEnabled = false, wasAlreadyPatched = true)
        assertEquals(previous, AdbPatchState.afterPatch(Emulator.RetroArch, previous, result, proxy))
    }

    @Test
    fun afterPatchKeepsPreviousStateOnFailure() {
        val previous = AdbPatchState(Emulator.RetroArch, "com.retroarch", proxy, hardcoreWasEnabled = true)
        val result = AdbCfgResult(AdbCfgOutcome.EmulatorRunning, "com.retroarch")
        assertEquals(previous, AdbPatchState.afterPatch(Emulator.RetroArch, previous, result, "127.0.0.1:9000"))
    }

    @Test
    fun afterPatchStoresNewProxyAndDetectedHardcore() {
        val result = AdbCfgResult(AdbCfgOutcome.Changed, "com.retroarch", hardcoreWasEnabled = true)
        val state = AdbPatchState.afterPatch(Emulator.RetroArch, null, result, proxy)
        assertEquals(AdbPatchState(Emulator.RetroArch, "com.retroarch", proxy, true), state)
        assertTrue(state!!.coversProxy(proxy))
        assertFalse(state.coversProxy("127.0.0.1:8081"))
    }

    @Test
    fun stateSurvivesJsonRoundTripAndRejectsForeignPackages() {
        val state = AdbPatchState(
            Emulator.Dolphin, "org.dolphinemu.dolphinemu", proxy, true,
            listOf(AdbGameSettingsOverride("GALE01.ini", "True"))
        )
        assertEquals(state, AdbPatchState.fromJson(Emulator.Dolphin, state.toJson()))
        assertNull(AdbPatchState.fromJson(Emulator.RetroArch, state.toJson()))
        val tampered = state.copy(gameSettings = listOf(AdbGameSettingsOverride("../x.ini", "True"))).toJson()
        assertEquals(emptyList<AdbGameSettingsOverride>(), AdbPatchState.fromJson(Emulator.Dolphin, tampered)!!.gameSettings)
    }

    @Test
    fun customPpssppPathSurvivesJsonAndBadPathsAreRejected() {
        val state = AdbPatchState(
            Emulator.Ppsspp, "org.ppsspp.ppsspp", proxy, false,
            customPath = "/storage/3432-3530/Saves/psp/PSP/SYSTEM/ppsspp.ini"
        )
        assertEquals(state, AdbPatchState.fromJson(Emulator.Ppsspp, state.toJson()))
        val escape = state.copy(customPath = "/storage/emulated/0/../../data/PSP/SYSTEM/ppsspp.ini").toJson()
        assertNull(AdbPatchState.fromJson(Emulator.Ppsspp, escape))
        val otherApp = state.copy(customPath = "/storage/emulated/0/Android/data/com.other/PSP/SYSTEM/ppsspp.ini").toJson()
        assertNull(AdbPatchState.fromJson(Emulator.Ppsspp, otherApp))
    }
}
