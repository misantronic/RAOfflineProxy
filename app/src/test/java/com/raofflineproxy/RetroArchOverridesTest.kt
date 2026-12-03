package com.raofflineproxy

import com.raofflineproxy.ui.RetroArchFallback
import com.raofflineproxy.ui.RetroArchOverrides
import com.raofflineproxy.ui.chooseRetroArchFallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RetroArchOverridesTest {
    private val proxyAddress = "127.0.0.1:4321"

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var configDir: File
    private lateinit var manifest: File

    @Before
    fun setUp() {
        configDir = tempFolder.newFolder("config")
        manifest = File(tempFolder.newFolder("app"), "manifest.json")
    }

    private fun overrides() = RetroArchOverrides(configDir, manifest, coreNames = listOf("Snes9x", "mGBA"))

    private fun file(path: String) = File(configDir, path)

    private fun write(path: String, content: String) = file(path).apply {
        parentFile?.mkdirs()
        writeText(content)
    }

    @Test
    fun apply_createsOverrideForBundledExistingAndRemappedCores() {
        file("Gambatte").mkdirs()
        file("remaps/Nestopia").mkdirs()

        overrides().apply(proxyAddress)

        listOf("Snes9x/Snes9x.cfg", "mGBA/mGBA.cfg", "Gambatte/Gambatte.cfg", "Nestopia/Nestopia.cfg").forEach {
            val content = file(it).readText()
            assertTrue(content.contains("cheevos_custom_host = \"$proxyAddress\""))
            assertTrue(content.contains("cheevos_hardcore_mode_enable = \"false\""))
        }
        assertFalse(file("remaps/remaps.cfg").exists())
        assertTrue(overrides().isPatched(proxyAddress))
    }

    @Test
    fun revert_removesEverythingItCreated() {
        file("Gambatte").mkdirs()

        overrides().apply(proxyAddress)
        overrides().revert()

        assertFalse(file("Snes9x").exists())
        assertFalse(file("mGBA").exists())
        assertTrue(file("Gambatte").isDirectory)
        assertFalse(file("Gambatte/Gambatte.cfg").exists())
        assertFalse(manifest.exists())
    }

    @Test
    fun revert_restoresExistingUserOverride() {
        val original = "video_smooth = \"true\"\ncheevos_hardcore_mode_enable = \"true\"\naudio_volume = \"2.0\"\n"
        write("Snes9x/Snes9x.cfg", original)

        overrides().apply(proxyAddress)
        overrides().revert()

        assertEquals(original, file("Snes9x/Snes9x.cfg").readText())
    }

    @Test
    fun applyTwice_keepsTheFirstSnapshot() {
        write("Snes9x/Snes9x.cfg", "cheevos_custom_host = \"example.test\"\n")

        overrides().apply(proxyAddress)
        overrides().apply("127.0.0.1:9999")
        overrides().revert()

        assertEquals("cheevos_custom_host = \"example.test\"\n", file("Snes9x/Snes9x.cfg").readText())
    }

    @Test
    fun apply_treatsLeftoverProxyValuesAsOurs() {
        write("Snes9x/Snes9x.cfg", "video_smooth = \"true\"\ncheevos_custom_host = \"$proxyAddress\"\n")

        overrides().apply(proxyAddress)
        overrides().revert()

        assertEquals("video_smooth = \"true\"\n", file("Snes9x/Snes9x.cfg").readText())
    }

    @Test
    fun revert_keepsSettingsSavedWhileActive() {
        overrides().apply(proxyAddress)
        file("Snes9x/Snes9x.cfg").appendText("video_smooth = \"true\"\n")

        overrides().revert()

        assertEquals("video_smooth = \"true\"\n", file("Snes9x/Snes9x.cfg").readText())
    }

    @Test
    fun revert_removesHostCopiedIntoGameOverride() {
        overrides().apply(proxyAddress)
        write(
            "Snes9x/Some Game.cfg",
            "video_smooth = \"true\"\ncheevos_custom_host = \"$proxyAddress\"\ncheevos_hardcore_mode_enable = \"false\"\n"
        )

        overrides().revert()

        assertEquals("video_smooth = \"true\"\n", file("Snes9x/Some Game.cfg").readText())
    }

    @Test
    fun revert_leavesSavedFullConfigsAlone() {
        overrides().apply(proxyAddress)
        val full = write("retroarch-1.cfg", "cheevos_custom_host = \"$proxyAddress\"\n")

        overrides().revert()

        assertEquals("cheevos_custom_host = \"$proxyAddress\"\n", full.readText())
    }

    @Test
    fun fallback_usesOverridesOnlyWhenTheCfgIsOutOfReach() {
        assertEquals(RetroArchFallback.None, chooseRetroArchFallback(false, 34, true, true, true))
        assertEquals(RetroArchFallback.None, chooseRetroArchFallback(true, 29, false, true, true))
        assertEquals(RetroArchFallback.AskForAllFiles, chooseRetroArchFallback(true, 34, false, true, true))
        assertEquals(RetroArchFallback.None, chooseRetroArchFallback(true, 34, false, false, true))
        assertEquals(RetroArchFallback.ConfigDirMissing, chooseRetroArchFallback(true, 34, true, true, false))
        assertEquals(RetroArchFallback.Overrides, chooseRetroArchFallback(true, 34, true, true, true))
    }
}
