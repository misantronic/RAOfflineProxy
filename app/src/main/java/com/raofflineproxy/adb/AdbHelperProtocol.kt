package com.raofflineproxy.adb

import com.raofflineproxy.BuildConfig
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

internal object AdbHelperProtocol {
    private const val MAGIC = 0x52414F50
    private const val PROTOCOL = 1
    const val VERSION: Int = PROTOCOL * 1_000_000 + BuildConfig.VERSION_CODE
    const val KEY_SIZE = 32
    const val MAX_PAYLOAD = MAX_CFG_BYTES + 64 * 1024

    const val OP_PING: Int = 0
    const val OP_RUN: Int = 1
    const val OP_EXIT: Int = 2

    const val STATUS_OK: Int = 0
    const val STATUS_DENIED: Int = 1
    const val STATUS_BAD_REQUEST: Int = 2

    private const val TARGET_CONFIG = 0
    private const val TARGET_PPSSPP = 1
    private const val TARGET_DOLPHIN_GAME = 2

    private val TARGET_COMMANDS = listOf<(AdbFileTarget) -> AdbFileCommand>(
        AdbFileCommand::IsRunning,
        AdbFileCommand::Exists,
        AdbFileCommand::EnsureBackup,
        AdbFileCommand::Read,
        AdbFileCommand::WriteTemp,
        AdbFileCommand::ReadTemp,
        AdbFileCommand::CommitTemp,
        AdbFileCommand::RemoveTemp
    )
    private const val CMD_FIND_DOLPHIN = 100
    private const val CMD_FIND_PPSSPP = 101
    private const val CMD_REVOKE_SECURE_SETTINGS = 102

    class Request(val key: ByteArray, val op: Int, val command: AdbFileCommand?, val stdin: ByteArray?)

    fun writeRequest(out: DataOutputStream, key: ByteArray, op: Int, command: AdbFileCommand? = null, stdin: ByteArray? = null) {
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.write(key)
        out.writeByte(op)
        if (op == OP_RUN) {
            writeCommand(out, requireNotNull(command))
            writeBytes(out, stdin)
        }
        out.flush()
    }

    /** Reads the header and key only, so a caller without the key never gets its command parsed. */
    fun readKey(input: DataInputStream): ByteArray {
        if (input.readInt() != MAGIC) throw IOException("Bad magic")
        if (input.readInt() != VERSION) throw IOException("Version mismatch")
        return ByteArray(KEY_SIZE).also(input::readFully)
    }

    fun readBody(input: DataInputStream, key: ByteArray): Request {
        val op = input.readUnsignedByte()
        if (op != OP_RUN) return Request(key, op, null, null)
        val command = readCommand(input)
        return Request(key, op, command, readBytes(input))
    }

    fun writeResult(out: DataOutputStream, result: ShellResult) {
        out.writeByte(STATUS_OK)
        out.writeInt(result.exitCode)
        writeBytes(out, result.stdout)
        out.writeUTF(result.stderr.take(4096))
        out.flush()
    }

    fun readResult(input: DataInputStream): ShellResult {
        val status = input.readUnsignedByte()
        if (status != STATUS_OK) throw IOException("Helper refused the request ($status)")
        val exitCode = input.readInt()
        val stdout = readBytes(input) ?: ByteArray(0)
        return ShellResult(exitCode, stdout, input.readUTF())
    }

    private fun writeCommand(out: DataOutputStream, command: AdbFileCommand) {
        val target = when (command) {
            is AdbFileCommand.IsRunning -> command.target
            is AdbFileCommand.Exists -> command.target
            is AdbFileCommand.EnsureBackup -> command.target
            is AdbFileCommand.Read -> command.target
            is AdbFileCommand.WriteTemp -> command.target
            is AdbFileCommand.ReadTemp -> command.target
            is AdbFileCommand.CommitTemp -> command.target
            is AdbFileCommand.RemoveTemp -> command.target
            is AdbFileCommand.FindDolphinHardcoreGameSettings -> {
                out.writeByte(CMD_FIND_DOLPHIN)
                out.writeUTF(command.packageName)
                return
            }
            AdbFileCommand.FindPpssppIni -> {
                out.writeByte(CMD_FIND_PPSSPP)
                return
            }
            AdbFileCommand.RevokeSecureSettings -> {
                out.writeByte(CMD_REVOKE_SECURE_SETTINGS)
                return
            }
            is AdbFileCommand.StartHelper, AdbFileCommand.GrantSecureSettings, AdbFileCommand.TurnOffWirelessDebugging ->
                throw IllegalArgumentException("Not a helper command")
        }
        val index = TARGET_COMMANDS.indexOfFirst { it(target) == command }
        require(index >= 0) { "Unknown command" }
        out.writeByte(index)
        writeTarget(out, target.spec)
    }

    private fun readCommand(input: DataInputStream): AdbFileCommand =
        when (val type = input.readUnsignedByte()) {
            CMD_FIND_DOLPHIN -> AdbFileCommand.FindDolphinHardcoreGameSettings(input.readUTF())
            CMD_FIND_PPSSPP -> AdbFileCommand.FindPpssppIni
            CMD_REVOKE_SECURE_SETTINGS -> AdbFileCommand.RevokeSecureSettings
            in TARGET_COMMANDS.indices -> TARGET_COMMANDS[type](readTarget(input).toTarget())
            else -> throw IOException("Unknown command $type")
        }

    private fun writeTarget(out: DataOutputStream, spec: AdbTargetSpec) {
        when (spec) {
            is AdbTargetSpec.Config -> {
                out.writeByte(TARGET_CONFIG)
                out.writeUTF(spec.file.name)
                out.writeUTF(spec.packageName)
            }
            is AdbTargetSpec.Ppsspp -> {
                out.writeByte(TARGET_PPSSPP)
                out.writeUTF(spec.packageName)
                out.writeUTF(spec.iniPath)
            }
            is AdbTargetSpec.DolphinGameSettings -> {
                out.writeByte(TARGET_DOLPHIN_GAME)
                out.writeUTF(spec.packageName)
                out.writeUTF(spec.fileName)
            }
        }
    }

    private fun readTarget(input: DataInputStream): AdbTargetSpec =
        when (val kind = input.readUnsignedByte()) {
            TARGET_CONFIG -> {
                val name = input.readUTF()
                val file = AdbConfigFile.entries.firstOrNull { it.name == name } ?: throw IOException("Unknown config file")
                AdbTargetSpec.Config(file, input.readUTF())
            }
            TARGET_PPSSPP -> AdbTargetSpec.Ppsspp(input.readUTF(), input.readUTF())
            TARGET_DOLPHIN_GAME -> AdbTargetSpec.DolphinGameSettings(input.readUTF(), input.readUTF())
            else -> throw IOException("Unknown target $kind")
        }

    private fun writeBytes(out: DataOutputStream, bytes: ByteArray?) {
        if (bytes == null) {
            out.writeInt(-1)
            return
        }
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readBytes(input: DataInputStream): ByteArray? {
        val size = input.readInt()
        if (size == -1) return null
        if (size < 0 || size > MAX_PAYLOAD) throw IOException("Payload too large: $size")
        return ByteArray(size).also(input::readFully)
    }
}
