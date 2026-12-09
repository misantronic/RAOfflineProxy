package com.raofflineproxy.adb

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal fun interface AdbHelperExecutor {
    fun execute(command: String, stdin: ByteArray?): ShellResult
}

internal enum class AdbHelperOutcome { Handled, Exit }

/** Serves one request. Only callers with the key reach the command parser, and only the fixed
 *  [AdbFileCommand] set can be decoded, so the helper never runs a shell line it was sent. */
internal class AdbHelperServer(private val key: ByteArray, private val executor: AdbHelperExecutor) {
    private val lock = Any()

    fun handle(input: InputStream, output: OutputStream): AdbHelperOutcome {
        val dataIn = DataInputStream(input)
        val dataOut = DataOutputStream(output)
        val sentKey = try {
            AdbHelperProtocol.readKey(dataIn)
        } catch (e: IOException) {
            dataOut.writeByte(AdbHelperProtocol.STATUS_DENIED)
            dataOut.flush()
            return AdbHelperOutcome.Handled
        }
        if (!MessageDigest.isEqual(sentKey, key)) {
            dataOut.writeByte(AdbHelperProtocol.STATUS_DENIED)
            dataOut.flush()
            return AdbHelperOutcome.Handled
        }
        val request = try {
            AdbHelperProtocol.readBody(dataIn, sentKey)
        } catch (e: Exception) {
            dataOut.writeByte(AdbHelperProtocol.STATUS_BAD_REQUEST)
            dataOut.flush()
            return AdbHelperOutcome.Handled
        }
        return when (request.op) {
            AdbHelperProtocol.OP_PING -> {
                dataOut.writeByte(AdbHelperProtocol.STATUS_OK)
                dataOut.writeInt(AdbHelperProtocol.VERSION)
                dataOut.flush()
                AdbHelperOutcome.Handled
            }
            AdbHelperProtocol.OP_EXIT -> {
                dataOut.writeByte(AdbHelperProtocol.STATUS_OK)
                dataOut.flush()
                AdbHelperOutcome.Exit
            }
            AdbHelperProtocol.OP_RUN -> {
                val command = requireNotNull(request.command)
                val result = synchronized(lock) { executor.execute(command.render(), request.stdin) }
                AdbHelperProtocol.writeResult(dataOut, result)
                AdbHelperOutcome.Handled
            }
            else -> {
                dataOut.writeByte(AdbHelperProtocol.STATUS_BAD_REQUEST)
                dataOut.flush()
                AdbHelperOutcome.Handled
            }
        }
    }
}

internal object ShellProcessExecutor : AdbHelperExecutor {
    private const val TIMEOUT_SECONDS = 120L

    override fun execute(command: String, stdin: ByteArray?): ShellResult {
        val process = ProcessBuilder("sh", "-c", command).start()
        val stderr = ByteArrayOutputStream()
        val stderrReader = thread(isDaemon = true) { drainCapped(process.errorStream, stderr, 4096) }
        val stdout = ByteArrayOutputStream()
        var complete = false
        val stdoutReader = thread(isDaemon = true) {
            complete = copyCapped(process.inputStream, stdout, AdbHelperProtocol.MAX_PAYLOAD)
        }
        runCatching { process.outputStream.use { out -> stdin?.let(out::write) } }
        stdoutReader.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
        if (stdoutReader.isAlive || !complete || !process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return ShellResult(-1, ByteArray(0), if (stdoutReader.isAlive) "Timed out" else "Output too large")
        }
        stderrReader.join(1000)
        return ShellResult(process.exitValue(), stdout.toByteArray(), stderr.toString(Charsets.UTF_8.name()))
    }

    private fun drainCapped(input: InputStream, out: ByteArrayOutputStream, cap: Int) {
        val buffer = ByteArray(4096)
        input.use {
            while (true) {
                val n = it.read(buffer)
                if (n < 0) return
                out.write(buffer, 0, minOf(n, cap - out.size()).coerceAtLeast(0))
            }
        }
    }

    private fun copyCapped(input: InputStream, out: ByteArrayOutputStream, cap: Int): Boolean {
        val buffer = ByteArray(16 * 1024)
        input.use {
            while (true) {
                val n = it.read(buffer)
                if (n < 0) return true
                if (out.size() + n > cap) return false
                out.write(buffer, 0, n)
            }
        }
    }
}
