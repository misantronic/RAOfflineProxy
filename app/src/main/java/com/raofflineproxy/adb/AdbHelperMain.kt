package com.raofflineproxy.adb

import android.util.Log
import com.raofflineproxy.BuildConfig
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

private const val TAG = "RAProxy/AdbHelper"
private const val WATCHDOG_INTERVAL_MS = 60_000L
private const val CLIENT_TIMEOUT_MS = 150_000

/** Entry point of the helper process. Started by [AdbFileCommand.StartHelper] through Wireless
 *  debugging as the shell user, so it keeps its rights until reboot, without Wi-Fi. */
object AdbHelperMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.firstOrNull()?.toIntOrNull()?.takeIf { it in 1024..65535 } ?: exit("bad port")
        val keyFile = File(HELPER_KEY_PATH)
        val key = runCatching { keyFile.readBytes() }.getOrNull() ?: exit("no key")
        keyFile.delete()
        if (key.size != AdbHelperProtocol.KEY_SIZE) exit("bad key")

        val server = runCatching { ServerSocket(port, 4, InetAddress.getByName(LOOPBACK_HOST)) }
            .getOrElse { exit("bind failed: ${it.message}") }
        Log.i(TAG, "helper ${AdbHelperProtocol.VERSION} listening on $port")
        startWatchdog(System.getenv("CLASSPATH").orEmpty())

        val handler = AdbHelperServer(key, ShellProcessExecutor)
        while (true) {
            val socket = runCatching { server.accept() }.getOrNull() ?: continue
            thread(isDaemon = true) {
                socket.use {
                    it.soTimeout = CLIENT_TIMEOUT_MS
                    val outcome = runCatching { handler.handle(it.getInputStream(), it.getOutputStream()) }
                        .onFailure { e -> Log.w(TAG, "request failed: ${e::class.simpleName}") }
                        .getOrNull()
                    if (outcome == AdbHelperOutcome.Exit) {
                        Log.i(TAG, "exit requested")
                        exitProcess(0)
                    }
                }
            }
        }
    }

    private fun startWatchdog(apkPath: String) {
        thread(isDaemon = true) {
            while (true) {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
                if (apkPath.isNotEmpty() && File(apkPath).exists()) continue
                if (!isAppInstalled()) {
                    Log.i(TAG, "app removed, exiting")
                    exitProcess(0)
                }
            }
        }
    }

    private fun isAppInstalled(): Boolean = runCatching {
        val process = ProcessBuilder("pm", "path", BuildConfig.APPLICATION_ID).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor(10, TimeUnit.SECONDS)
        output.contains("package:")
    }.getOrDefault(true)

    private fun exit(reason: String): Nothing {
        Log.w(TAG, "helper not started: $reason")
        exitProcess(1)
    }
}
