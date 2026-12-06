package com.raofflineproxy.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

class AdbShellProtocolTest {

    @Test
    fun packetHasIdAndLittleEndianLength() {
        val packet = AdbShellProtocol.packet(AdbShellProtocol.ID_STDIN, byteArrayOf(7, 8, 9))
        assertArrayEquals(byteArrayOf(0, 3, 0, 0, 0, 7, 8, 9), packet)
    }

    @Test
    fun stdinIsChunkedAndEndsWithCloseStdin() {
        val data = ByteArray(AdbShellProtocol.MAX_STDIN_CHUNK * 2 + 10) { (it % 251).toByte() }
        val packets = AdbShellProtocol.stdinPackets(data)
        assertEquals(4, packets.size)
        assertArrayEquals(byteArrayOf(AdbShellProtocol.ID_CLOSE_STDIN.toByte(), 0, 0, 0, 0), packets.last())
        val joined = ByteArrayOutputStream()
        packets.dropLast(1).forEach { joined.write(it, 5, it.size - 5) }
        assertArrayEquals(data, joined.toByteArray())
    }

    @Test
    fun emptyStdinOnlyClosesStdin() {
        assertEquals(1, AdbShellProtocol.stdinPackets(ByteArray(0)).size)
    }

    @Test
    fun readResultCollectsStdoutStderrAndExitCode() {
        val stream = ByteArrayOutputStream().apply {
            write(AdbShellProtocol.packet(AdbShellProtocol.ID_STDOUT, "ab".toByteArray()))
            write(AdbShellProtocol.packet(AdbShellProtocol.ID_STDERR, "warn".toByteArray()))
            write(AdbShellProtocol.packet(AdbShellProtocol.ID_STDOUT, "cd".toByteArray()))
            write(AdbShellProtocol.packet(AdbShellProtocol.ID_EXIT, byteArrayOf(1)))
        }.toByteArray()
        val result = AdbShellProtocol.readResult(ByteArrayInputStream(stream), 1024)
        assertEquals(1, result.exitCode)
        assertEquals("abcd", result.stdout.toString(Charsets.UTF_8))
        assertEquals("warn", result.stderr)
    }

    @Test(expected = EOFException::class)
    fun readResultFailsWithoutExitPacket() {
        val stream = AdbShellProtocol.packet(AdbShellProtocol.ID_STDOUT, "x".toByteArray())
        AdbShellProtocol.readResult(ByteArrayInputStream(stream), 1024)
    }

    @Test
    fun readResultRejectsOversizedOutput() {
        val stream = ByteArrayOutputStream().apply {
            write(AdbShellProtocol.packet(AdbShellProtocol.ID_STDOUT, ByteArray(600)))
            write(AdbShellProtocol.packet(AdbShellProtocol.ID_STDOUT, ByteArray(600)))
            write(AdbShellProtocol.packet(AdbShellProtocol.ID_EXIT, byteArrayOf(0)))
        }.toByteArray()
        val error = runCatching { AdbShellProtocol.readResult(ByteArrayInputStream(stream), 1000) }.exceptionOrNull()
        assertTrue(error is IOException)
    }

    @Test
    fun destinationUsesRawShellV2() {
        assertEquals("shell,v2,raw:pidof x", AdbShellProtocol.destination("pidof x"))
    }
}
