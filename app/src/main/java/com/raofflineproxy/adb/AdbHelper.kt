package com.raofflineproxy.adb

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import com.raofflineproxy.PrefsConstants
import com.raofflineproxy.isLoopbackPortAvailable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom

private const val TAG = "RAProxy/AdbHelper"
private const val KEY_HELPER_PORT = "adb_helper_port"
private const val KEY_HELPER_KEY = "adb_helper_key"
private const val CONNECT_TIMEOUT_MS = 500
private const val PING_TIMEOUT_MS = 2_000
private const val RUN_TIMEOUT_MS = 150_000
private const val LAUNCH_WAIT_MS = 5_000L

internal class AdbHelperClient(private val port: Int, private val key: ByteArray) : RestrictedAdbShell {

    override fun run(command: AdbFileCommand, stdin: ByteArray?): ShellResult =
        exchange(RUN_TIMEOUT_MS) { out, input ->
            AdbHelperProtocol.writeRequest(out, key, AdbHelperProtocol.OP_RUN, command, stdin)
            AdbHelperProtocol.readResult(input).also {
                Log.d(TAG, "helper ${command::class.simpleName} exit=${it.exitCode}")
            }
        }

    fun ping(): Boolean = runCatching {
        exchange(PING_TIMEOUT_MS) { out, input ->
            AdbHelperProtocol.writeRequest(out, key, AdbHelperProtocol.OP_PING)
            input.readUnsignedByte() == AdbHelperProtocol.STATUS_OK && input.readInt() == AdbHelperProtocol.VERSION
        }
    }.getOrDefault(false)

    fun exit() {
        runCatching {
            exchange(PING_TIMEOUT_MS) { out, input ->
                AdbHelperProtocol.writeRequest(out, key, AdbHelperProtocol.OP_EXIT)
                input.readUnsignedByte()
            }
        }
    }

    private fun <T> exchange(timeoutMs: Int, block: (DataOutputStream, DataInputStream) -> T): T =
        Socket().use { socket ->
            socket.connect(InetSocketAddress(LOOPBACK_HOST, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = timeoutMs
            block(DataOutputStream(socket.getOutputStream().buffered()), DataInputStream(socket.getInputStream().buffered()))
        }
}

/** The helper process that keeps ADB rights after Wi-Fi is gone. Blocking: never call it on the
 *  main thread. */
internal object AdbHelper {

    fun aliveClient(context: Context): AdbHelperClient? {
        val client = storedClient(context) ?: return null
        return client.takeIf { it.ping() }
    }

    fun launch(context: Context, adbShell: RestrictedAdbShell): AdbHelperClient? {
        val apkPath = context.applicationInfo.sourceDir
        if (!isValidApkPath(apkPath)) {
            Log.w(TAG, "helper not started: unexpected APK path")
            return null
        }
        val port = pickPort() ?: return null
        val key = ByteArray(AdbHelperProtocol.KEY_SIZE).also(SecureRandom()::nextBytes)
        prefs(context).edit {
            putInt(KEY_HELPER_PORT, port)
            putString(KEY_HELPER_KEY, Base64.encodeToString(key, Base64.NO_WRAP))
        }
        val start = runCatching {
            adbShell.run(AdbFileCommand.StartHelper(apkPath, port, AdbHelperMain::class.java.name), key)
        }.getOrNull()
        if (start?.ok != true) {
            Log.w(TAG, "helper start command failed: exit=${start?.exitCode} ${start?.stderr?.take(200)}")
            return null
        }
        val client = AdbHelperClient(port, key)
        val deadline = System.currentTimeMillis() + LAUNCH_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (client.ping()) {
                Log.i(TAG, "helper running on port $port")
                return client
            }
            Thread.sleep(250)
        }
        Log.w(TAG, "helper did not answer after start")
        return null
    }

    fun stop(context: Context) {
        storedClient(context)?.exit()
        prefs(context).edit {
            remove(KEY_HELPER_PORT)
            remove(KEY_HELPER_KEY)
        }
    }

    private fun storedClient(context: Context): AdbHelperClient? {
        val prefs = prefs(context)
        val port = prefs.getInt(KEY_HELPER_PORT, 0).takeIf { it in 1024..65535 } ?: return null
        val key = prefs.getString(KEY_HELPER_KEY, null)
            ?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
            ?.takeIf { it.size == AdbHelperProtocol.KEY_SIZE }
            ?: return null
        return AdbHelperClient(port, key)
    }

    private fun pickPort(): Int? {
        val random = SecureRandom()
        repeat(20) {
            val port = 20_000 + random.nextInt(40_000)
            if (isLoopbackPortAvailable(port)) return port
        }
        Log.w(TAG, "helper not started: no free port")
        return null
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PrefsConstants.PREFS_NAME, Context.MODE_PRIVATE)
}
