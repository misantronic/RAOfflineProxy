package com.raofflineproxy.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class AdbHelperProtocolTest {

    private val key = ByteArray(AdbHelperProtocol.KEY_SIZE) { it.toByte() }
    private val retroArch = AdbFileTarget.config(AdbConfigFile.RetroArch, "com.retroarch.aarch64")

    private fun request(key: ByteArray, op: Int, command: AdbFileCommand? = null, stdin: ByteArray? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        AdbHelperProtocol.writeRequest(DataOutputStream(bytes), key, op, command, stdin)
        return bytes.toByteArray()
    }

    private fun serve(request: ByteArray, executor: AdbHelperExecutor = AdbHelperExecutor { _, _ -> error("not called") }): Pair<AdbHelperOutcome, DataInputStream> {
        val out = ByteArrayOutputStream()
        val outcome = AdbHelperServer(key, executor).handle(ByteArrayInputStream(request), out)
        return outcome to DataInputStream(ByteArrayInputStream(out.toByteArray()))
    }

    @Test
    fun everyHelperCommandRoundTrips() {
        val commands = listOf(
            AdbFileCommand.IsRunning(retroArch),
            AdbFileCommand.Exists(retroArch),
            AdbFileCommand.EnsureBackup(retroArch),
            AdbFileCommand.Read(retroArch),
            AdbFileCommand.WriteTemp(retroArch),
            AdbFileCommand.ReadTemp(retroArch),
            AdbFileCommand.CommitTemp(retroArch),
            AdbFileCommand.RemoveTemp(retroArch),
            AdbFileCommand.Exists(AdbFileTarget.config(AdbConfigFile.Dolphin, "org.dolphinemu.dolphinemu")),
            AdbFileCommand.Exists(AdbFileTarget.config(AdbConfigFile.Ppsspp, "org.ppsspp.ppsspp")),
            AdbFileCommand.Read(AdbFileTarget.ppsspp("org.ppsspp.ppsspp", "/storage/emulated/0/Games/PSP/SYSTEM/ppsspp.ini")),
            AdbFileCommand.CommitTemp(AdbFileTarget.dolphinGameSettings("org.dolphinemu.dolphinemu", "GALE01.ini")),
            AdbFileCommand.FindDolphinHardcoreGameSettings("org.dolphinemu.dolphinemu"),
            AdbFileCommand.FindPpssppIni,
            AdbFileCommand.RevokeSecureSettings
        )
        for (command in commands) {
            val input = DataInputStream(ByteArrayInputStream(request(key, AdbHelperProtocol.OP_RUN, command, byteArrayOf(1, 2))))
            val decoded = AdbHelperProtocol.readBody(input, AdbHelperProtocol.readKey(input))
            assertEquals(command, decoded.command)
            assertEquals(command.render(), decoded.command?.render())
            assertArrayEquals(byteArrayOf(1, 2), decoded.stdin)
        }
    }

    @Test
    fun runExecutesRenderedCommandAndReturnsResult() {
        var executed: String? = null
        var input: ByteArray? = null
        val (outcome, response) = serve(request(key, AdbHelperProtocol.OP_RUN, AdbFileCommand.WriteTemp(retroArch), "cfg".toByteArray())) { command, stdin ->
            executed = command
            input = stdin
            ShellResult(0, "ok".toByteArray(), "")
        }
        assertEquals(AdbHelperOutcome.Handled, outcome)
        assertEquals(AdbFileCommand.WriteTemp(retroArch).render(), executed)
        assertArrayEquals("cfg".toByteArray(), input)
        val result = AdbHelperProtocol.readResult(response)
        assertEquals(0, result.exitCode)
        assertArrayEquals("ok".toByteArray(), result.stdout)
    }

    @Test
    fun wrongKeyIsDeniedBeforeParsing() {
        val wrong = ByteArray(AdbHelperProtocol.KEY_SIZE) { 7 }
        val (_, response) = serve(request(wrong, AdbHelperProtocol.OP_RUN, AdbFileCommand.Read(retroArch)))
        assertEquals(AdbHelperProtocol.STATUS_DENIED, response.readUnsignedByte())
    }

    @Test
    fun garbageIsDenied() {
        val (_, response) = serve("cat /etc/passwd\n".toByteArray())
        assertEquals(AdbHelperProtocol.STATUS_DENIED, response.readUnsignedByte())
    }

    @Test
    fun packageOutsideAllowListIsRejected() {
        val bytes = request(key, AdbHelperProtocol.OP_RUN, AdbFileCommand.FindDolphinHardcoreGameSettings("org.dolphinemu.dolphinemu"))
        val forged = String(bytes, Charsets.ISO_8859_1)
            .replace("org.dolphinemu.dolphinemu", "com.evilemus.dolphinemu.x")
            .toByteArray(Charsets.ISO_8859_1)
        val (_, response) = serve(forged)
        assertEquals(AdbHelperProtocol.STATUS_BAD_REQUEST, response.readUnsignedByte())
    }

    @Test
    fun pingAnswersVersionAndExitStops() {
        val (pingOutcome, ping) = serve(request(key, AdbHelperProtocol.OP_PING))
        assertEquals(AdbHelperOutcome.Handled, pingOutcome)
        assertEquals(AdbHelperProtocol.STATUS_OK, ping.readUnsignedByte())
        assertEquals(AdbHelperProtocol.VERSION, ping.readInt())
        val (exitOutcome, _) = serve(request(key, AdbHelperProtocol.OP_EXIT))
        assertEquals(AdbHelperOutcome.Exit, exitOutcome)
    }

    @Test
    fun startHelperIsNeverSentToTheHelper() {
        val start = AdbFileCommand.StartHelper("/data/app/~~abc==/com.raofflineproxy-x==/base.apk", 40000, "com.raofflineproxy.adb.AdbHelperMain")
        val failed = runCatching { request(key, AdbHelperProtocol.OP_RUN, start) }
        assertTrue(failed.isFailure)
    }

    @Test
    fun adbOnlyCommandsAreNeverSentToTheHelper() {
        for (command in listOf(AdbFileCommand.GrantSecureSettings, AdbFileCommand.TurnOffWirelessDebugging)) {
            val failed = runCatching { request(key, AdbHelperProtocol.OP_RUN, command) }
            assertTrue(failed.isFailure)
        }
    }

    @Test
    fun secureSettingsCommandsOnlyNameThisApp() {
        assertEquals(
            "pm grant 'com.raofflineproxy' android.permission.WRITE_SECURE_SETTINGS",
            AdbFileCommand.GrantSecureSettings.render()
        )
        assertEquals(
            "pm revoke 'com.raofflineproxy' android.permission.WRITE_SECURE_SETTINGS",
            AdbFileCommand.RevokeSecureSettings.render()
        )
    }

    @Test
    fun startHelperValidatesItsArguments() {
        assertTrue(isValidApkPath("/data/app/~~abc==/com.raofflineproxy-x==/base.apk"))
        assertTrue(isValidApkPath("/data/app/com.raofflineproxy-1/base.apk"))
        assertFalse(isValidApkPath("/data/local/tmp/base.apk"))
        assertFalse(isValidApkPath("/data/app/../../tmp/base.apk"))
        assertFalse(isValidApkPath("/data/app/x';reboot;'/base.apk"))
        assertTrue(runCatching { AdbFileCommand.StartHelper("/data/app/x/base.apk", 80, "A") }.isFailure)
        assertTrue(runCatching { AdbFileCommand.StartHelper("/data/app/x/base.apk", 40000, "a;b") }.isFailure)
        val render = AdbFileCommand.StartHelper("/data/app/x/base.apk", 40000, "com.raofflineproxy.adb.AdbHelperMain").render()
        assertTrue(render.startsWith("umask 077; kill \$(pidof $HELPER_PROCESS_NAME) 2>/dev/null; "))
        assertTrue(render.contains("cat > $HELPER_KEY_PATH"))
        assertTrue(render.contains("setsid app_process /system/bin --nice-name=$HELPER_PROCESS_NAME 'com.raofflineproxy.adb.AdbHelperMain' 40000"))
    }

    @Test
    fun nullStdinStaysNull() {
        val input = DataInputStream(ByteArrayInputStream(request(key, AdbHelperProtocol.OP_RUN, AdbFileCommand.Read(retroArch))))
        assertNull(AdbHelperProtocol.readBody(input, AdbHelperProtocol.readKey(input)).stdin)
    }
}
