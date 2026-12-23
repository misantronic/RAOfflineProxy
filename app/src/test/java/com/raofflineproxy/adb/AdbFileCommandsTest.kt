package com.raofflineproxy.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.Signature

class AdbFileCommandsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun commandsUseFixedQuotedPaths() {
        val target = AdbFileTarget.config(AdbConfigFile.RetroArch, "com.retroarch.aarch64")
        val cfg = "'/storage/emulated/0/Android/data/com.retroarch.aarch64/files/retroarch.cfg'"
        val tmpPath = "'/storage/emulated/0/Android/data/com.retroarch.aarch64/files/retroarch.cfg.raofflineproxy-tmp'"
        assertEquals("pidof 'com.retroarch.aarch64'", AdbFileCommand.IsRunning(target).render())
        assertEquals("cat $cfg", AdbFileCommand.Read(target).render())
        assertEquals("cat > $tmpPath", AdbFileCommand.WriteTemp(target).render())
        assertEquals("[ ! -e $tmpPath ] || { cat $tmpPath > $cfg && rm -f $tmpPath; }", AdbFileCommand.CommitTemp(target).render())
        assertTrue(AdbFileCommand.EnsureBackup(target).render().startsWith("test -e '/storage/emulated/0/Android/data/com.retroarch.aarch64/files/retroarch.raofflineproxy.cfg' || "))
    }

    @Test
    fun dolphinPathsAndListingAreFixed() {
        val target = AdbFileTarget.config(AdbConfigFile.Dolphin, "org.dolphinemu.dolphinemu")
        assertEquals("/storage/emulated/0/Android/data/org.dolphinemu.dolphinemu/files/Config/RetroAchievements.ini", target.path)
        assertEquals("/storage/emulated/0/Android/data/org.dolphinemu.dolphinemu/files/Config/RetroAchievements.raofflineproxy.ini", target.backupPath)
        val dir = "'/storage/emulated/0/Android/data/org.dolphinemu.dolphinemu/files/GameSettings'"
        assertEquals(
            "if [ -d $dir ]; then grep -r -l -i -E '^[[:space:]]*HardcoreEnabled[[:space:]]*=[[:space:]]*true' $dir; [ \$? -le 1 ]; fi",
            AdbFileCommand.FindDolphinHardcoreGameSettings("org.dolphinemu.dolphinemu").render()
        )
        val game = AdbFileTarget.dolphinGameSettings("org.dolphinemu.dolphinemu", "GALE01.ini")
        assertEquals(null, game.backupPath)
    }

    @Test
    fun listingKeepsOnlyDirectFilesWithValidNames() {
        val dir = "/storage/emulated/0/Android/data/org.dolphinemu.dolphinemu/files/GameSettings"
        val output = listOf("$dir/GALE01.ini", "$dir/sub/GZLE01.ini", "$dir/../escape.ini", "/other/GALE01.ini", "$dir/GALE01.ini", "").joinToString("\n")
        assertEquals(listOf("GALE01.ini"), parseDolphinGameSettingsListing("org.dolphinemu.dolphinemu", output))
    }

    @Test
    fun ppssppPathsAreLimitedToStorageMemsticks() {
        assertTrue(isValidPpssppIniPath("/storage/emulated/0/PSP/SYSTEM/ppsspp.ini"))
        assertTrue(isValidPpssppIniPath("/storage/3432-3530/Saves/psp/PSP/SYSTEM/ppsspp.ini"))
        assertTrue(isValidPpssppIniPath("/storage/emulated/0/My Games/PSP/SYSTEM/ppsspp.ini"))
        assertFalse(isValidPpssppIniPath("/storage/emulated/0/Android/data/x/PSP/SYSTEM/ppsspp.ini"))
        assertFalse(isValidPpssppIniPath("/storage/emulated/0/a/../PSP/SYSTEM/ppsspp.ini"))
        assertFalse(isValidPpssppIniPath("/data/PSP/SYSTEM/ppsspp.ini"))
        assertFalse(isValidPpssppIniPath("/storage/emulated/0/PSP/SYSTEM/other.ini"))
        assertFalse(isValidPpssppIniPath("/storage/emulated/0/a\nb/PSP/SYSTEM/ppsspp.ini"))
        assertFalse(isValidPpssppIniPath("/storage/emulated/0//PSP/SYSTEM/ppsspp.ini"))
    }

    @Test
    fun pickedFolderBecomesIniCandidates() {
        assertEquals("/storage/3432-3530/Saves/psp", storagePathFromTreeDocumentId("3432-3530:Saves/psp"))
        assertEquals("/storage/emulated/0", storagePathFromTreeDocumentId("primary:"))
        assertEquals(null, storagePathFromTreeDocumentId("downloads:x"))
        assertEquals(
            listOf("/storage/3432-3530/Saves/psp/PSP/SYSTEM/ppsspp.ini"),
            ppssppIniPathsForFolder("/storage/3432-3530/Saves/psp")
        )
        assertEquals(
            listOf("/storage/3432-3530/Saves/psp/PSP/PSP/SYSTEM/ppsspp.ini", "/storage/3432-3530/Saves/psp/PSP/SYSTEM/ppsspp.ini"),
            ppssppIniPathsForFolder("/storage/3432-3530/Saves/psp/PSP")
        )
        assertEquals(emptyList<String>(), ppssppIniPathsForFolder("/storage/emulated/0/Android/data/org.ppsspp.ppsspp/files"))
    }

    @Test
    fun ppssppSearchSkipsAndroidFolderAndKeepsValidResults() {
        val command = AdbFileCommand.FindPpssppIni.render()
        assertTrue(command.contains("-maxdepth 6"))
        assertTrue(command.contains("-path \"\$s/Android\" -prune"))
        val output = "/storage/3432-3530/Saves/psp/PSP/SYSTEM/ppsspp.ini\n/storage/emulated/0/Android/data/x/PSP/SYSTEM/ppsspp.ini\n"
        assertEquals(listOf("/storage/3432-3530/Saves/psp/PSP/SYSTEM/ppsspp.ini"), parsePpssppSearchResults(output))
    }

    @Test
    fun gameSettingsNamesAreStrict() {
        assertTrue(isValidGameSettingsName("GALE01.ini"))
        assertTrue(isValidGameSettingsName("R5W.INI"))
        assertFalse(isValidGameSettingsName("../GALE01.ini"))
        assertFalse(isValidGameSettingsName("a/b.ini"))
        assertFalse(isValidGameSettingsName(".hidden.ini"))
        assertFalse(isValidGameSettingsName("x'; rm -rf .ini"))
        assertFalse(isValidGameSettingsName("notes.txt"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun gameSettingsTargetRejectsBadNames() {
        AdbFileTarget.dolphinGameSettings("org.dolphinemu.dolphinemu", "../../retroarch.cfg")
    }

    @Test
    fun quoteEscapesSingleQuotes() {
        assertEquals("'a'\\''b'", AdbFileCommand.quote("a'b"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun targetRejectsPackagesOutsideAllowList() {
        AdbFileTarget.config(AdbConfigFile.RetroArch, "org.dolphinemu.dolphinemu")
    }

    @Test(expected = IllegalArgumentException::class)
    fun listingRejectsForeignPackages() {
        AdbFileCommand.FindDolphinHardcoreGameSettings("com.retroarch")
    }

    @Test
    fun pairingCodeMustBeSixDigits() {
        assertTrue(isValidPairingCode("123456"))
        assertTrue(isValidPairingCode(" 123456 "))
        assertFalse(isValidPairingCode("12345"))
        assertFalse(isValidPairingCode("12345a"))
        assertFalse(isValidPairingCode("1234567"))
    }

    @Test
    fun adbPortPropertyIsParsedStrictly() {
        assertEquals(37733, parseAdbPort("37733\n"))
        assertEquals(null, parseAdbPort(""))
        assertEquals(null, parseAdbPort("0"))
        assertEquals(null, parseAdbPort("70000"))
        assertEquals(null, parseAdbPort("abc"))
        assertEquals(null, parseAdbPort(null))
    }

    @Test
    fun keyMaterialIsCreatedOnceAndCertificateMatchesKey() {
        val dir = tmp.newFolder("adb")
        val created = AdbKeyMaterial.loadOrCreate(dir)
        val loaded = AdbKeyMaterial.loadOrCreate(dir)
        assertEquals(created.certificate, loaded.certificate)
        assertTrue(created.privateKey.encoded.contentEquals(loaded.privateKey.encoded))
        loaded.certificate.checkValidity()
        loaded.certificate.verify(loaded.certificate.publicKey)
        val signed = Signature.getInstance("SHA256withRSA").run {
            initSign(loaded.privateKey); update(byteArrayOf(1, 2, 3)); sign()
        }
        val verified = Signature.getInstance("SHA256withRSA").run {
            initVerify(loaded.certificate.publicKey); update(byteArrayOf(1, 2, 3)); verify(signed)
        }
        assertTrue(verified)
        AdbKeyMaterial.delete(dir)
        assertEquals(null, AdbKeyMaterial.load(dir))
    }
}
