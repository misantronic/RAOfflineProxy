package com.raofflineproxy.ui

import java.io.File
import java.io.IOException
import rikka.shizuku.Shizuku

private const val SHELL_TEMP_SUFFIX = ".raofflineproxy.tmp"

// Writes through a temp file and copies over the target, so a broken pipe cannot truncate the
// config and the target keeps its owner and permissions.
private const val SHELL_WRITE_SCRIPT =
    "cat > \"\$2\" && [ \$(wc -c < \"\$2\") -eq \"\$3\" ] && cat \"\$2\" > \"\$1\"; status=\$?; rm -f \"\$2\"; exit \$status"
private const val SHELL_LIST_FILES_SCRIPT =
    "cd \"\$1\" || exit 1; for f in *; do if [ -f \"\$f\" ]; then printf '%s\\n' \"\$f\"; fi; done"

internal interface PatchFiles {
    fun forceStop(packageNames: List<String>)
    fun isFile(path: String): Boolean
    fun isDirectory(path: String): Boolean
    fun isWritableFile(path: String): Boolean
    fun fileNames(directory: String): List<String>
    fun read(path: String): String
    fun write(path: String, content: String)
    fun writeAtomically(path: String, content: String)
}

internal object DirectPatchFiles : PatchFiles {
    override fun forceStop(packageNames: List<String>) {
        packageNames.forEach { packageName ->
            runCatching {
                Runtime.getRuntime().exec(arrayOf("/system/bin/am", "force-stop", packageName)).waitFor()
            }
        }
    }

    override fun isFile(path: String): Boolean = File(path).isFile

    override fun isDirectory(path: String): Boolean = File(path).isDirectory

    override fun isWritableFile(path: String): Boolean =
        File(path).let { it.isFile && it.canRead() && it.canWrite() }

    override fun fileNames(directory: String): List<String> =
        File(directory).listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()

    override fun read(path: String): String = File(path).readText()

    override fun write(path: String, content: String) {
        File(path).writeText(content)
    }

    override fun writeAtomically(path: String, content: String) {
        writeDolphinFileAtomically(File(path), content)
    }
}

internal class ShellResult(val exitCode: Int, val stdout: String, val stderr: String)

internal fun interface ShellRunner {
    fun run(command: Array<String>, input: ByteArray?): ShellResult
}

internal class ShellPatchFiles(private val runner: ShellRunner) : PatchFiles {
    override fun forceStop(packageNames: List<String>) {
        packageNames.forEach { packageName ->
            runCatching { runner.run(arrayOf("/system/bin/am", "force-stop", packageName), null) }
        }
    }

    override fun isFile(path: String): Boolean = succeeds("test -f \"\$1\"", path)

    override fun isDirectory(path: String): Boolean = succeeds("test -d \"\$1\"", path)

    override fun isWritableFile(path: String): Boolean =
        succeeds("test -f \"\$1\" && test -r \"\$1\" && test -w \"\$1\"", path)

    override fun fileNames(directory: String): List<String> =
        runChecked(SHELL_LIST_FILES_SCRIPT, listOf(directory)).stdout.lines().filter { it.isNotEmpty() }

    override fun read(path: String): String = runChecked("cat \"\$1\"", listOf(path)).stdout

    override fun write(path: String, content: String) {
        val bytes = content.toByteArray()
        runChecked(SHELL_WRITE_SCRIPT, listOf(path, path + SHELL_TEMP_SUFFIX, bytes.size.toString()), bytes)
    }

    override fun writeAtomically(path: String, content: String) = write(path, content)

    private fun succeeds(script: String, path: String): Boolean = runScript(script, listOf(path)).exitCode == 0

    private fun runChecked(script: String, args: List<String>, input: ByteArray? = null): ShellResult {
        val result = runScript(script, args, input)
        if (result.exitCode != 0) {
            throw IOException("Shell command failed (exit ${result.exitCode}) for ${args.first()}: ${result.stderr.trim()}")
        }
        return result
    }

    private fun runScript(script: String, args: List<String>, input: ByteArray? = null): ShellResult =
        runner.run(arrayOf("sh", "-c", script, "sh") + args, input)
}

internal object ShizukuShellRunner : ShellRunner {
    override fun run(command: Array<String>, input: ByteArray?): ShellResult {
        val process = newShizukuProcess(command)
        return try {
            process.outputStream.use { stream -> input?.let(stream::write) }
            val stdout = process.inputStream.use { it.readBytes() }.decodeToString()
            val stderr = process.errorStream.use { it.readBytes() }.decodeToString()
            ShellResult(process.waitFor(), stdout, stderr)
        } finally {
            process.destroy()
        }
    }

    // Shizuku 13 keeps newProcess private, but it is the only shell that works without a user
    // service. proguard-rules.pro keeps the method for this lookup.
    private fun newShizukuProcess(command: Array<String>): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        method.isAccessible = true
        return method.invoke(null, command, null, null) as Process
    }
}
