package com.raofflineproxy.ui

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.util.Log
import androidx.core.content.edit
import com.raofflineproxy.PrefsConstants
import java.io.File

private const val TAG = "RAProxy/PpssppSearch"
private const val KEY_PPSSPP_INI_FILE_PATH = "ppsspp_ini_file_path"
private const val MAX_MEMSTICK_DEPTH = 3

internal fun findPpssppIniWithAllFilesAccess(context: Context): File? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !Environment.isExternalStorageManager()) return null
    val prefs = context.getSharedPreferences(PrefsConstants.PREFS_NAME, Context.MODE_PRIVATE)
    prefs.getString(KEY_PPSSPP_INI_FILE_PATH, null)
        ?.let(::File)
        ?.takeIf { it.isFile && it.canWrite() }
        ?.let { return it }

    val startedAt = System.currentTimeMillis()
    val found = searchPpssppIni(storageRoots(context))
    Log.i(TAG, "search found=${found.size} durationMs=${System.currentTimeMillis() - startedAt}")
    val ini = found.singleOrNull()?.takeIf { it.canWrite() }
    prefs.edit {
        if (ini == null) remove(KEY_PPSSPP_INI_FILE_PATH) else putString(KEY_PPSSPP_INI_FILE_PATH, ini.path)
    }
    return ini
}

internal fun searchPpssppIni(roots: List<File>, maxMemstickDepth: Int = MAX_MEMSTICK_DEPTH): List<File> {
    val results = mutableListOf<File>()

    fun visit(dir: File, depth: Int) {
        File(dir, "$PPSSPP_PSP_DIR/$PPSSPP_SYSTEM_DIR/$PPSSPP_INI_FILE").takeIf { it.isFile }?.let { results += it }
        if (depth >= maxMemstickDepth) return
        dir.listFiles()
            ?.filter { it.isDirectory && !(depth == 0 && it.name.equals("Android", ignoreCase = true)) }
            ?.sortedBy { it.name }
            ?.forEach { visit(it, depth + 1) }
    }

    roots.distinctBy { it.path }.filter { it.isDirectory }.forEach { visit(it, 0) }
    return results.distinctBy { it.path }
}

private fun storageRoots(context: Context): List<File> {
    val volumes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        context.getSystemService(StorageManager::class.java)?.storageVolumes?.mapNotNull { it.directory }.orEmpty()
    } else {
        emptyList()
    }
    return listOf(Environment.getExternalStorageDirectory()) + volumes
}
