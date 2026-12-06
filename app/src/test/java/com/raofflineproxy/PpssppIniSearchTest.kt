package com.raofflineproxy

import com.raofflineproxy.ui.searchPpssppIni
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PpssppIniSearchTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun ini(root: File, memstick: String): File =
        File(root, "$memstick/PSP/SYSTEM/ppsspp.ini".trimStart('/')).apply {
            parentFile!!.mkdirs()
            writeText("[Achievements]\n")
        }

    @Test
    fun findsCustomFolderOnSecondVolume() {
        val internal = temp.newFolder("internal")
        val sdCard = temp.newFolder("sdcard")
        File(internal, "Roms/psp").mkdirs()
        val expected = ini(sdCard, "Saves/psp")

        assertEquals(listOf(expected), searchPpssppIni(listOf(internal, sdCard)))
    }

    @Test
    fun findsMemstickAtStorageRoot() {
        val root = temp.newFolder("root")
        val expected = ini(root, "")

        assertEquals(listOf(expected), searchPpssppIni(listOf(root)))
    }

    @Test
    fun skipsAndroidFolderAndTooDeepFolders() {
        val root = temp.newFolder("root")
        ini(root, "Android/data/org.ppsspp.ppsspp/files")
        ini(root, "a/b/c/d")
        val expected = ini(root, "a/b/c")

        assertEquals(listOf(expected), searchPpssppIni(listOf(root)))
    }

    @Test
    fun reportsEveryCopyAndIgnoresDuplicateRoots() {
        val root = temp.newFolder("root")
        val first = ini(root, "Games/PPSSPP")
        val second = ini(root, "backup")

        assertEquals(setOf(first, second), searchPpssppIni(listOf(root, root)).toSet())
        assertEquals(2, searchPpssppIni(listOf(root, root)).size)
    }
}
