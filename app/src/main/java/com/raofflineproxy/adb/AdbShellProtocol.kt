package com.raofflineproxy.adb

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object AdbShellProtocol {
    const val ID_STDIN: Int = 0
    const val ID_STDOUT: Int = 1
    const val ID_STDERR: Int = 2
    const val ID_EXIT: Int = 3
    const val ID_CLOSE_STDIN: Int = 4

    private const val HEADER_SIZE = 5
    const val MAX_STDIN_CHUNK = 4000

    fun destination(command: String): String = "shell,v2,raw:$command"

    fun packet(id: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(HEADER_SIZE + payload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(id.toByte())
            .putInt(payload.size)
            .put(payload)
            .array()

    fun stdinPackets(data: ByteArray): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + MAX_STDIN_CHUNK, data.size)
            packets += packet(ID_STDIN, data.copyOfRange(offset, end))
            offset = end
        }
        packets += packet(ID_CLOSE_STDIN)
        return packets
    }

    fun readResult(input: InputStream, maxOutputBytes: Int): ShellResult {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val header = ByteArray(HEADER_SIZE)
        while (true) {
            if (!readFully(input, header)) {
                throw EOFException("Shell stream closed before exit status")
            }
            val id = header[0].toInt() and 0xFF
            val length = ByteBuffer.wrap(header, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (length < 0 || length > maxOutputBytes) throw IOException("Shell packet too large: $length")
            val payload = ByteArray(length)
            if (!readFully(input, payload)) throw EOFException("Shell packet truncated")
            when (id) {
                ID_STDOUT -> {
                    if (stdout.size() + length > maxOutputBytes) throw IOException("Shell output too large")
                    stdout.write(payload)
                }
                ID_STDERR -> if (stderr.size() < 4096) stderr.write(payload, 0, minOf(length, 4096 - stderr.size()))
                ID_EXIT -> {
                    val code = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else -1
                    return ShellResult(code, stdout.toByteArray(), stderr.toString(Charsets.UTF_8.name()))
                }
            }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) return false
            read += n
        }
        return true
    }
}

internal class ShellResult(val exitCode: Int, val stdout: ByteArray, val stderr: String) {
    val ok: Boolean get() = exitCode == 0
}
