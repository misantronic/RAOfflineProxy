package com.raofflineproxy.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import com.raofflineproxy.BuildConfig
import com.raofflineproxy.PrefsConstants
import com.raofflineproxy.R
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import com.raofflineproxy.ui.Emulator
import com.raofflineproxy.ui.MainActivity
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val TAG = "RAProxy/AdbSetup"
private const val CHANNEL_ID = "adb_setup"
private const val NOTIFICATION_ID = 4120
private const val KEY_PAIRING_CODE = "pairing_code"
private const val KEY_E2E_FORCE_PAIRING = "e2e_force_adb_pairing"

private val finishedIds = AtomicLong()

internal enum class AdbSetupOperation { Patch, Revert, RestoreOnStop }

internal sealed class AdbSetupStatus {
    data object Idle : AdbSetupStatus()
    data class Working(val operation: AdbSetupOperation) : AdbSetupStatus()
    data class Finished(
        val operation: AdbSetupOperation,
        val success: Boolean,
        val message: String,
        val notice: String? = null,
        val needsPpssppFolder: Boolean = false,
        // Two runs with the same result must still differ: the status is a StateFlow, which drops
        // a value equal to the last one a slow collector saw, and the proxy would then never start.
        val id: Long = finishedIds.incrementAndGet()
    ) : AdbSetupStatus()
}

class AdbSetupService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pairingCodes = Channel<String>(Channel.CONFLATED)
    private var job: Job? = null
    private var pairingForced = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PATCH -> begin(AdbSetupOperation.Patch, emulatorsFrom(intent))
            ACTION_REVERT -> begin(AdbSetupOperation.Revert, emptyList())
            ACTION_RESTORE_ON_STOP -> begin(AdbSetupOperation.RestoreOnStop, emptyList())
            ACTION_PAIRING_CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_PAIRING_CODE)?.toString().orEmpty()
                if (job?.isActive == true) {
                    pairingCodes.trySend(code.trim())
                    notifyStep(getString(R.string.adb_setup_pairing))
                }
            }
            ACTION_CANCEL -> {
                job?.cancel()
                finish(AdbSetupStatus.Finished(currentOperation ?: AdbSetupOperation.Patch, false, getString(R.string.adb_setup_cancelled)))
            }
            else -> if (job?.isActive != true) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private var currentOperation: AdbSetupOperation? = null

    private fun emulatorsFrom(intent: Intent): List<Emulator> {
        val ids = intent.getStringArrayExtra(EXTRA_EMULATORS).orEmpty().toSet()
        return AdbEmulators.ALL.filter { it.prefsId in ids }
    }

    private fun begin(operation: AdbSetupOperation, emulators: List<Emulator>) {
        if (job?.isActive == true) return
        currentOperation = operation
        ensureChannel()
        val paired = AdbPatchStore.wasPaired(this)
        val notification = if (operation == AdbSetupOperation.RestoreOnStop) {
            buildNotification(getString(R.string.adb_setup_restoring), askForCode = false)
        } else if (paired) {
            buildNotification(getString(R.string.adb_setup_reconnecting), askForCode = false)
        } else {
            buildNotification(getString(R.string.adb_setup_waiting), askForCode = true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        statusFlow.value = AdbSetupStatus.Working(operation)
        while (pairingCodes.tryReceive().isSuccess) Unit
        pairingForced = isPairingForced()
        job = scope.launch {
            val status = try {
                withTimeoutOrNull(10.minutes) { run(operation, emulators) }
                    ?: AdbSetupStatus.Finished(operation, false, getString(R.string.adb_setup_timeout))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "setup failed: ${e::class.simpleName}: ${e.message}")
                AdbSetupStatus.Finished(operation, false, getString(R.string.adb_setup_error, e::class.simpleName))
            }
            finish(status)
        }
    }

    // Emulators accept any ADB key, so e2e tests have to ask for the pairing step.
    private fun isPairingForced(): Boolean =
        BuildConfig.ADB_PAIRING_CAN_BE_FORCED &&
            getSharedPreferences(PrefsConstants.PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_E2E_FORCE_PAIRING, false)

    private suspend fun run(operation: AdbSetupOperation, emulators: List<Emulator>): AdbSetupStatus.Finished {
        AdbHelper.aliveClient(this)?.let { helper ->
            return AdbPatchRunner(this, helper).run(operation, emulators)
        }
        val keys = AdbKeyMaterial.loadOrCreate(adbKeyDirectory(this))
        val manager = AppAdbConnectionManager(keys)
        val connectDiscovery = AdbServiceDiscovery(this, AdbServiceDiscovery.CONNECT)
        val pairingDiscovery = AdbServiceDiscovery(this, AdbServiceDiscovery.PAIRING)
        connectDiscovery.start()
        pairingDiscovery.start()
        val turnedOn = AdbWirelessSwitch.turnOn(this)
        if (turnedOn) notifyStep(getString(R.string.adb_setup_turning_on))
        try {
            if (operation == AdbSetupOperation.RestoreOnStop) {
                val connected = withTimeoutOrNull(RESTORE_CONNECT_TIMEOUT) {
                    connect(manager, connectDiscovery, pairingDiscovery, interactive = false)
                } == true
                if (!connected) {
                    return AdbSetupStatus.Finished(operation, false, getString(R.string.adb_setup_restore_unreachable))
                }
            } else {
                connect(manager, connectDiscovery, pairingDiscovery, interactive = true)
            }
            notifyStep(getString(R.string.adb_setup_patching))
            val adbShell = AdbConnectionShell(manager)
            if (operation != AdbSetupOperation.Revert) {
                grantSecureSettings(adbShell)
                AdbHelper.launch(this, adbShell)
            }
            val result = AdbPatchRunner(this, adbShell).run(operation, emulators)
            // Revert took the permission back, so only the ADB shell can turn it off now.
            if (turnedOn && !AdbWirelessSwitch.hasPermission(this)) {
                runCatching { adbShell.run(AdbFileCommand.TurnOffWirelessDebugging, null) }
            }
            return result
        } finally {
            connectDiscovery.stop()
            pairingDiscovery.stop()
            runCatching { manager.disconnect() }
            if (turnedOn) AdbWirelessSwitch.turnOff(this)
        }
    }

    /** Lets the app turn on Wireless debugging by itself after the next restart. */
    private fun grantSecureSettings(adbShell: RestrictedAdbShell) {
        if (AdbWirelessSwitch.hasPermission(this)) return
        val result = runCatching { adbShell.run(AdbFileCommand.GrantSecureSettings, null) }.getOrNull()
        Log.i(TAG, "grant secure settings exit=${result?.exitCode} granted=${AdbWirelessSwitch.hasPermission(this)}")
    }

    private suspend fun connect(
        manager: AppAdbConnectionManager,
        connectDiscovery: AdbServiceDiscovery,
        pairingDiscovery: AdbServiceDiscovery,
        interactive: Boolean
    ): Boolean {
        val failed = mutableSetOf<AdbEndpoint>()
        val unreachableAt = mutableMapOf<AdbEndpoint, Long>()
        val startedAt = System.currentTimeMillis()
        var askedToEnable = false
        var lastFoundAt = startedAt
        var restarted = false
        var askedToRestart = false
        var unreachableInARow = 0
        while (currentCoroutineContext().isActive) {
            val candidates = (
                listOfNotNull(readAdbTlsPortProperty()?.let { AdbEndpoint(LOOPBACK_HOST, it) }) +
                    connectDiscovery.endpoints.value
                ).distinct()
            val now = System.currentTimeMillis()
            // Android 12 announces Wireless debugging only when it starts, and a new app process
            // may never hear an older announcement. Only a restart of Wireless debugging helps.
            if (candidates.isNotEmpty() || !isWirelessDebuggingOn(this)) lastFoundAt = now
            if (now - lastFoundAt > NOT_FOUND_RESTART_MS) {
                if (!restarted && AdbWirelessSwitch.restart(this)) {
                    restarted = true
                    lastFoundAt = System.currentTimeMillis()
                } else if (interactive && !askedToRestart) {
                    askedToRestart = true
                    notifyStep(
                        getString(R.string.adb_setup_restart_wireless_debugging),
                        askForCode = pairingForced || !AdbPatchStore.wasPaired(this)
                    )
                }
            }
            val endpoint = candidates.firstOrNull { it !in failed && now - (unreachableAt[it] ?: 0L) > 2000 }
            if (endpoint != null) {
                when (tryConnect(manager, endpoint)) {
                    ConnectAttempt.Connected -> {
                        AdbPatchStore.markPaired(this)
                        return true
                    }
                    ConnectAttempt.NeedsPairing -> {
                        if (!interactive) return false
                        askedToEnable = true
                        failed += endpoint
                        notifyStep(getString(R.string.adb_setup_needs_pairing), askForCode = true)
                    }
                    ConnectAttempt.Unreachable -> {
                        unreachableAt[endpoint] = System.currentTimeMillis()
                        if (++unreachableInARow >= STALE_PORT_ATTEMPTS) {
                            unreachableInARow = 0
                            unreachableAt.clear()
                            connectDiscovery.restart()
                        }
                    }
                }
            }
            if (!interactive) {
                delay(500)
                continue
            }
            if (!askedToEnable && AdbPatchStore.wasPaired(this) && !isWirelessDebuggingOn(this) &&
                System.currentTimeMillis() - startedAt > 3000
            ) {
                askedToEnable = true
                notifyStep(getString(R.string.adb_setup_turn_on_wireless_debugging))
            }

            val code = pairingCodes.tryReceive().getOrNull()
            if (code != null) {
                if (!isValidPairingCode(code)) {
                    notifyStep(getString(R.string.adb_setup_bad_code), askForCode = true)
                } else if (pair(manager, pairingDiscovery.endpoint, code)) {
                    pairingForced = false
                    failed.clear()
                    unreachableAt.clear()
                    lastFoundAt = System.currentTimeMillis()
                    askedToRestart = false
                    notifyStep(getString(R.string.adb_setup_connecting))
                } else {
                    notifyStep(getString(R.string.adb_setup_pairing_failed), askForCode = true)
                }
            }
            delay(500)
        }
        return false
    }

    private enum class ConnectAttempt { Connected, NeedsPairing, Unreachable }

    private fun tryConnect(manager: AppAdbConnectionManager, endpoint: AdbEndpoint): ConnectAttempt {
        if (pairingForced) return ConnectAttempt.NeedsPairing
        return try {
            runCatching { manager.disconnect() }
            val ok = manager.connect(endpoint.host, endpoint.port) && manager.isConnected
            Log.i(TAG, "connect port=${endpoint.port} loopback=${endpoint.host == LOOPBACK_HOST} result=$ok")
            if (ok) ConnectAttempt.Connected else ConnectAttempt.Unreachable
        } catch (e: AdbPairingRequiredException) {
            Log.i(TAG, "connect port=${endpoint.port} needs pairing")
            ConnectAttempt.NeedsPairing
        } catch (e: AdbAuthenticationFailedException) {
            Log.i(TAG, "connect port=${endpoint.port} auth failed")
            ConnectAttempt.NeedsPairing
        } catch (e: Exception) {
            Log.i(TAG, "connect port=${endpoint.port} failed: ${e::class.simpleName}")
            ConnectAttempt.Unreachable
        }
    }

    private suspend fun pair(manager: AppAdbConnectionManager, pairing: StateFlow<AdbEndpoint?>, code: String): Boolean {
        val endpoint = withTimeoutOrNull(15.seconds) { pairing.filterNotNull().first() } ?: run {
            Log.w(TAG, "pairing service not found")
            return false
        }
        return try {
            manager.pair(endpoint.host, endpoint.port, code).also { Log.i(TAG, "pair result=$it") }
        } catch (e: Exception) {
            Log.w(TAG, "pair failed: ${e::class.simpleName}: ${e.message}")
            false
        }
    }

    private fun finish(status: AdbSetupStatus.Finished) {
        statusFlow.value = status
        stopForeground(STOP_FOREGROUND_DETACH)
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(status.message, askForCode = false, ongoing = false))
        stopSelf()
    }

    private fun notifyStep(text: String, askForCode: Boolean = false) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text, askForCode))
    }

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.adb_setup_channel),
            NotificationManager.IMPORTANCE_HIGH
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, askForCode: Boolean, ongoing: Boolean = true): Notification {
        val target = if (ongoing) {
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(this, MainActivity::class.java)
        }
        val open = PendingIntent.getActivity(
            this, if (ongoing) 3 else 0, target,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_notification)
            .setContentTitle(getString(R.string.adb_setup_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STATUS)
        if (ongoing) {
            if (askForCode) builder.addAction(pairingCodeAction())
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_close),
                    getString(R.string.adb_setup_cancel),
                    servicePendingIntent(ACTION_CANCEL, 2, mutable = false)
                ).build()
            )
        }
        return builder.build()
    }

    private fun pairingCodeAction(): Notification.Action {
        val input = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel(getString(R.string.adb_setup_code_hint))
            .build()
        return Notification.Action.Builder(
            Icon.createWithResource(this, R.mipmap.ic_notification),
            getString(R.string.adb_setup_enter_code),
            servicePendingIntent(ACTION_PAIRING_CODE, 1, mutable = true)
        ).addRemoteInput(input).build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int, mutable: Boolean): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        val intent = Intent(this, AdbSetupService::class.java).setAction(action).setPackage(packageName)
        return PendingIntent.getService(this, requestCode, intent, flags)
    }

    companion object {
        private const val ACTION_PATCH = "com.raofflineproxy.adb.PATCH"
        private const val ACTION_REVERT = "com.raofflineproxy.adb.REVERT"
        private const val ACTION_RESTORE_ON_STOP = "com.raofflineproxy.adb.RESTORE_ON_STOP"
        private const val ACTION_PAIRING_CODE = "com.raofflineproxy.adb.PAIRING_CODE"
        private const val ACTION_CANCEL = "com.raofflineproxy.adb.CANCEL"
        private const val EXTRA_EMULATORS = "emulators"
        private val RESTORE_CONNECT_TIMEOUT = 20.seconds
        private const val NOT_FOUND_RESTART_MS = 6_000L
        private const val STALE_PORT_ATTEMPTS = 3

        private val statusFlow = MutableStateFlow<AdbSetupStatus>(AdbSetupStatus.Idle)
        internal val status: StateFlow<AdbSetupStatus> = statusFlow

        internal fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        internal fun isRunning(): Boolean = statusFlow.value is AdbSetupStatus.Working

        internal fun isWirelessDebuggingOn(context: Context): Boolean =
            Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1

        internal fun patch(context: Context, emulators: List<Emulator>) {
            val intent = Intent(context, AdbSetupService::class.java)
                .setAction(ACTION_PATCH)
                .putExtra(EXTRA_EMULATORS, emulators.map { it.prefsId }.toTypedArray())
            context.startForegroundService(intent)
        }

        internal fun revert(context: Context) {
            context.startForegroundService(Intent(context, AdbSetupService::class.java).setAction(ACTION_REVERT))
        }

        internal fun canRestoreOnStop(context: Context): Boolean {
            val reachable = isWirelessDebuggingOn(context) || AdbWirelessSwitch.canTurnOn(context)
            val result = !isRunning() && reachable && AdbPatchStore.wasPaired(context) &&
                AdbPatchStore.loadAll(context).isNotEmpty()
            if (!result) Log.i(TAG, "restore on stop not possible: reachable=$reachable ${AdbWirelessSwitch.describe(context)}")
            return result
        }

        /** Runs the operation in this process through the helper, without Wi-Fi or a notification.
         *  Returns false when no helper is running, so the caller falls back to the service. */
        internal suspend fun runWithHelper(context: Context, operation: AdbSetupOperation, emulators: List<Emulator>): Boolean {
            if (isRunning()) return false
            statusFlow.value = AdbSetupStatus.Working(operation)
            val finished = withContext(Dispatchers.IO) {
                val helper = AdbHelper.aliveClient(context) ?: return@withContext null
                try {
                    AdbPatchRunner(context, helper).run(operation, emulators)
                } catch (e: Exception) {
                    Log.w(TAG, "helper ${operation.name} failed: ${e::class.simpleName}: ${e.message}")
                    AdbSetupStatus.Finished(operation, false, context.getString(R.string.adb_setup_error, e::class.simpleName))
                }
            }
            statusFlow.value = finished ?: AdbSetupStatus.Idle
            return finished != null
        }

        internal fun restoreOnStop(context: Context) {
            context.startForegroundService(Intent(context, AdbSetupService::class.java).setAction(ACTION_RESTORE_ON_STOP))
        }
    }
}
