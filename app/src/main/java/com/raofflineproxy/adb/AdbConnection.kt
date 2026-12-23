package com.raofflineproxy.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

private const val TAG = "RAProxy/Adb"
private const val DEVICE_NAME = "RAOfflineProxy"
private const val OPEN_TIMEOUT_MS = 5_000L
private const val OPEN_ATTEMPTS = 3

internal fun adbKeyDirectory(context: Context): File = File(context.noBackupFilesDir, "adb")

internal class AppAdbConnectionManager(private val keys: AdbKeyMaterial) : AbsAdbConnectionManager() {
    init {
        api = Build.VERSION.SDK_INT
        setTimeout(10, TimeUnit.SECONDS)
        isThrowOnUnauthorised = true
    }

    override fun getPrivateKey(): PrivateKey = keys.privateKey

    override fun getCertificate(): Certificate = keys.certificate

    override fun getDeviceName(): String = DEVICE_NAME
}

internal class AdbConnectionShell(private val manager: AbsAdbConnectionManager) : RestrictedAdbShell {
    override fun run(command: AdbFileCommand, stdin: ByteArray?): ShellResult {
        val destination = AdbShellProtocol.destination(command.render())
        val opened = retryWhileStuck(
            OPEN_ATTEMPTS,
            OPEN_TIMEOUT_MS,
            onStuck = { Log.w(TAG, "shell ${command::class.simpleName} did not open, attempt $it") }
        ) { manager.openStream(destination) }
        opened.use { stream ->
            val output = stream.openOutputStream()
            AdbShellProtocol.stdinPackets(stdin ?: ByteArray(0)).forEach { output.write(it) }
            output.flush()
            val result = AdbShellProtocol.readResult(BufferFirstInputStream(stream), MAX_CFG_BYTES + 64 * 1024)
            Log.d(TAG, "shell ${command::class.simpleName} exit=${result.exitCode}")
            return result
        }
    }
}

/** libadb 3.1.1 sends OPEN and then waits for the answer without checking whether it is already
 *  there (MuntashirAkon/libadb-android#36). A fast answer gets lost and openStream() never returns.
 *  An interrupt ends that wait. The device may have started the command anyway, so every command
 *  has to be safe to run twice. */
internal fun <T> retryWhileStuck(attempts: Int, timeoutMs: Long, onStuck: (attempt: Int) -> Unit, block: () -> T): T {
    repeat(attempts) { index ->
        val task = FutureTask(block)
        thread(name = "adb-open", isDaemon = true) { task.run() }
        try {
            return try {
                task.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // cancel() fails when the result arrived just now.
                if (task.cancel(true)) {
                    onStuck(index + 1)
                    return@repeat
                }
                task.get()
            }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
    throw IOException("ADB stream did not open")
}

private class BufferFirstInputStream(private val stream: AdbStream) : InputStream() {
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        try {
            stream.read(b, off, len)
        } catch (_: IOException) {
            -1
        }
}

internal data class AdbEndpoint(val host: String, val port: Int)

internal const val LOOPBACK_HOST = "127.0.0.1"

internal fun parseAdbPort(raw: String?): Int? = raw?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }

internal fun readAdbTlsPortProperty(): Int? = runCatching {
    val process = ProcessBuilder("getprop", "service.adb.tls.port").redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    process.waitFor(2, TimeUnit.SECONDS)
    parseAdbPort(output)
}.getOrNull()

private fun isLocalAddress(address: InetAddress): Boolean =
    address.isLoopbackAddress || runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .any { it.address.contentEquals(address.address) }
    }.getOrDefault(false)

internal class AdbServiceDiscovery(context: Context, private val serviceType: String) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val endpointFlow = MutableStateFlow<AdbEndpoint?>(null)
    val endpoint: StateFlow<AdbEndpoint?> = endpointFlow
    private val endpointsFlow = MutableStateFlow<List<AdbEndpoint>>(emptyList())
    val endpoints: StateFlow<List<AdbEndpoint>> = endpointsFlow
    private val resolved = LinkedHashMap<Pair<String, AdbEndpoint>, AdbEndpoint>()
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var running = false

    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private fun newDiscoveryListener() = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
            Log.w(TAG, "mdns $serviceType start failed code=$errorCode")
        }
        override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
        override fun onServiceFound(info: NsdServiceInfo) = enqueue(info)
        override fun onServiceLost(info: NsdServiceInfo) {
            synchronized(this@AdbServiceDiscovery) {
                if (!resolved.keys.removeAll { it.first == info.serviceName }) return
                publish()
            }
            Log.i(TAG, "mdns $serviceType lost")
        }
    }

    fun start() {
        val listener = synchronized(this) {
            if (running) return
            running = true
            newDiscoveryListener().also { discoveryListener = it }
        }
        nsd.discoverServices("_$serviceType._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stop() {
        val listener = synchronized(this) {
            if (!running) return
            running = false
            pending.clear()
            discoveryListener.also { discoveryListener = null }
        } ?: return
        runCatching { nsd.stopServiceDiscovery(listener) }
    }

    /** Forgets what was found and asks the network again. Newer Android versions keep answering
     *  with a cached port after Wireless debugging restarted on a new one. */
    fun restart() {
        stop()
        synchronized(this) {
            resolved.clear()
            publish()
        }
        Log.i(TAG, "mdns $serviceType restarted")
        start()
    }

    private fun enqueue(info: NsdServiceInfo) {
        synchronized(this) {
            if (!running) return
            pending.addLast(info)
            if (resolving) return
            resolving = true
        }
        resolveNext()
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        val next = synchronized(this) {
            pending.removeFirstOrNull().also { if (it == null) resolving = false }
        } ?: return
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mdns $serviceType resolve failed code=$errorCode")
                resolveNext()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                accept(info)
                resolveNext()
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun accept(info: NsdServiceInfo) {
        val address = info.host
        val local = address != null && isLocalAddress(address)
        Log.i(TAG, "mdns $serviceType resolved port=${info.port} ipv6=${address is Inet6Address} local=$local")
        if (address == null || !local || info.port <= 0) return
        val host = if (address is Inet4Address) address.hostAddress ?: LOOPBACK_HOST else LOOPBACK_HOST
        synchronized(this) {
            if (!running) return
            val endpoint = AdbEndpoint(host, info.port)
            resolved.remove(info.serviceName to endpoint)
            resolved[info.serviceName to endpoint] = endpoint
            publish()
        }
    }

    private fun publish() {
        val newestFirst = resolved.values.reversed().distinct()
        endpointsFlow.value = newestFirst
        endpointFlow.value = newestFirst.firstOrNull()
    }

    companion object {
        const val PAIRING = "adb-tls-pairing"
        const val CONNECT = "adb-tls-connect"
    }
}
