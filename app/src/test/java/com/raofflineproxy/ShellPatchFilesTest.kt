package com.raofflineproxy

import com.raofflineproxy.ui.ShellPatchFiles
import com.raofflineproxy.ui.ShellResult
import com.raofflineproxy.ui.ShellRunner
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShellPatchFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val localShell = ShellRunner { command, input -> runLocally(command, input) }
    private val files = ShellPatchFiles(localShell)

    private fun runLocally(command: Array<String>, input: ByteArray?): ShellResult {
        val process = ProcessBuilder(*command).start()
        process.outputStream.use { stream -> input?.let(stream::write) }
        val stdout = process.inputStream.readBytes().decodeToString()
        val stderr = process.errorStream.readBytes().decodeToString()
        return ShellResult(process.waitFor(), stdout, stderr)
    }

    private fun configFile(content: String): File =
        File(folder.newFolder("Retro Arch's \$data"), "retroarch.cfg").apply { writeText(content) }

    @Test
    fun readReturnsContentFromPathsWithSpacesAndShellCharacters() {
        val config = configFile("cheevos_username = \"Jöran\"\n\n")

        assertEquals("cheevos_username = \"Jöran\"\n\n", files.read(config.path))
    }

    @Test
    fun writeReplacesContentAndRemovesTempFile() {
        val config = configFile("old content that is longer than the new one")

        files.write(config.path, "new = \"ü $(id)\"\n")

        assertEquals("new = \"ü $(id)\"\n", config.readText())
        assertEquals(listOf("retroarch.cfg"), config.parentFile!!.list()!!.toList())
    }

    @Test
    fun writeKeepsTargetWhenInputArrivesIncomplete() {
        val config = configFile("original")
        val brokenPipe = ShellPatchFiles { command, input ->
            runLocally(command, input?.copyOf(input.size / 2))
        }

        assertThrows(IOException::class.java) { brokenPipe.write(config.path, "replacement content") }
        assertEquals("original", config.readText())
        assertEquals(listOf("retroarch.cfg"), config.parentFile!!.list()!!.toList())
    }

    @Test
    fun readThrowsForMissingFile() {
        assertThrows(IOException::class.java) { files.read(File(folder.root, "missing.cfg").path) }
    }

    @Test
    fun fileChecksDistinguishFilesAndDirectories() {
        val config = configFile("content")

        assertTrue(files.isFile(config.path))
        assertTrue(files.isWritableFile(config.path))
        assertFalse(files.isDirectory(config.path))
        assertTrue(files.isDirectory(config.parentFile!!.path))
        assertFalse(files.isFile(config.parentFile!!.path))
        assertFalse(files.isFile(File(folder.root, "missing.cfg").path))
    }

    @Test
    fun fileNamesListsOnlyFiles() {
        val directory = folder.newFolder("GameSettings")
        File(directory, "GALE01.ini").writeText("a")
        File(directory, "Game With Spaces.ini").writeText("b")
        File(directory, "nested").mkdir()

        assertEquals(setOf("GALE01.ini", "Game With Spaces.ini"), files.fileNames(directory.path).toSet())
        assertTrue(files.fileNames(folder.newFolder("empty").path).isEmpty())
    }

    @Test
    fun forceStopRunsActivityManagerForEachPackage() {
        val commands = mutableListOf<List<String>>()
        val recording = ShellPatchFiles { command, _ ->
            commands += command.toList()
            ShellResult(0, "", "")
        }

        recording.forceStop(listOf("com.retroarch.aarch64", "com.retroarch"))

        assertEquals(
            listOf(
                listOf("/system/bin/am", "force-stop", "com.retroarch.aarch64"),
                listOf("/system/bin/am", "force-stop", "com.retroarch")
            ),
            commands
        )
    }
}
