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
import com.raofflineproxy.PrefsConstants
import com.raofflineproxy.R
import com.raofflineproxy.data.AppDatabase
import com.raofflineproxy.proxy.loadLoginCredentials
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import com.raofflineproxy.proxyValue
import com.raofflineproxy.ui.Emulator
import com.raofflineproxy.ui.MainActivity
import com.raofflineproxy.ui.resolveInstalledPackage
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val TAG = "RAProxy/AdbSetup"
private const val CHANNEL_ID = "adb_setup"
private const val NOTIFICATION_ID = 4120
private const val KEY_PAIRING_CODE = "pairing_code"

internal enum class AdbSetupOperation { Patch, Revert, RestoreOnStop }

internal sealed class AdbSetupStatus {
    data object Idle : AdbSetupStatus()
    data class Working(val operation: AdbSetupOperation) : AdbSetupStatus()
    data class Finished(
        val operation: AdbSetupOperation,
        val success: Boolean,
        val message: String,
        val notice: String? = null,
        val needsPpssppFolder: Boolean = false
    ) : AdbSetupStatus()
}

class AdbSetupService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pairingCodes = Channel<String>(Channel.CONFLATED)
    private var job: Job? = null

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

    private suspend fun run(operation: AdbSetupOperation, emulators: List<Emulator>): AdbSetupStatus.Finished {
        val keys = AdbKeyMaterial.loadOrCreate(adbKeyDirectory(this))
        val manager = AppAdbConnectionManager(keys)
        val connectDiscovery = AdbServiceDiscovery(this, AdbServiceDiscovery.CONNECT)
        val pairingDiscovery = AdbServiceDiscovery(this, AdbServiceDiscovery.PAIRING)
        connectDiscovery.start()
        pairingDiscovery.start()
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
            return when (operation) {
                AdbSetupOperation.Patch -> patch(manager, emulators)
                AdbSetupOperation.Revert -> revert(manager)
                AdbSetupOperation.RestoreOnStop -> restoreOnStop(manager)
            }
        } finally {
            connectDiscovery.stop()
            pairingDiscovery.stop()
            runCatching { manager.disconnect() }
        }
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
        while (currentCoroutineContext().isActive) {
            val candidates = (
                listOfNotNull(readAdbTlsPortProperty()?.let { AdbEndpoint(LOOPBACK_HOST, it) }) +
                    connectDiscovery.endpoints.value
                ).distinct()
            val now = System.currentTimeMillis()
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
                    ConnectAttempt.Unreachable -> unreachableAt[endpoint] = System.currentTimeMillis()
                }
            }
            if (!interactive) {
                delay(500)
                continue
            }
            if (!askedToEnable && AdbPatchStore.wasPaired(this) && System.currentTimeMillis() - startedAt > 3000) {
                askedToEnable = true
                notifyStep(getString(R.string.adb_setup_turn_on_wireless_debugging))
            }

            val code = pairingCodes.tryReceive().getOrNull()
            if (code != null) {
                if (!isValidPairingCode(code)) {
                    notifyStep(getString(R.string.adb_setup_bad_code), askForCode = true)
                } else if (pair(manager, pairingDiscovery.endpoint, code)) {
                    failed.clear()
                    unreachableAt.clear()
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

    private fun tryConnect(manager: AppAdbConnectionManager, endpoint: AdbEndpoint): ConnectAttempt =
        try {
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

    private suspend fun patch(manager: AppAdbConnectionManager, emulators: List<Emulator>): AdbSetupStatus.Finished {
        val proxy = proxyValue(this)
        val patcher = AdbConfigPatcher(AdbConnectionShell(manager))
        val credentials = if (Emulator.Dolphin in emulators) {
            loadLoginCredentials(AppDatabase.getInstance(this))
        } else {
            null
        }
        val patched = mutableListOf<Emulator>()
        val skipped = mutableListOf<Emulator>()
        for (emulator in emulators) {
            val previous = AdbPatchStore.load(this, emulator)
            val installed = resolveInstalledPackage(this, emulator.packageCandidates)
            val knownPaths = if (emulator == Emulator.Ppsspp) AdbPatchStore.ppssppFolderPaths(this) else emptyList()
            val result = patcher.patch(emulator, listOfNotNull(installed), proxy, credentials, previous, knownPaths)
            Log.i(TAG, "patch ${emulator.prefsId} outcome=${result.outcome} pkg=${result.packageName} step=${result.failedStep} games=${result.gameSettings.size}")
            if (result.outcome == AdbCfgOutcome.CfgNotFound) {
                AdbPatchStore.setSkipped(this, emulator, true)
                skipped += emulator
                continue
            }
            if (!result.success) {
                return AdbSetupStatus.Finished(AdbSetupOperation.Patch, false, failureMessage(emulator, result))
            }
            AdbPatchStore.setSkipped(this, emulator, false)
            AdbPatchStore.save(this, emulator, AdbPatchState.afterPatch(emulator, previous, result, proxy))
            patched += emulator
        }
        val needsPpssppFolder = Emulator.Ppsspp in skipped
        val notice = listOfNotNull(
            skipped.filter { it != Emulator.Ppsspp }.takeIf { it.isNotEmpty() }?.let { list ->
                getString(R.string.adb_setup_patch_skipped, list.joinToString { it.displayName })
            },
            getString(R.string.adb_setup_ppsspp_not_found).takeIf { needsPpssppFolder }
        ).joinToString(" ").ifEmpty { null }
        val done = patched.takeIf { it.isNotEmpty() }?.let { list ->
            getString(R.string.adb_setup_patch_done, list.joinToString { it.displayName }, proxy)
        }
        val message = listOfNotNull(done, notice).joinToString(" ")
        return AdbSetupStatus.Finished(AdbSetupOperation.Patch, true, message, notice, needsPpssppFolder)
    }

    private fun revert(manager: AppAdbConnectionManager): AdbSetupStatus.Finished {
        val failure = revertAll(manager)
        if (failure != null) return AdbSetupStatus.Finished(AdbSetupOperation.Revert, false, failure)
        AdbPatchStore.clearSkipped(this)
        PrefsConstants.saveWirelessDebuggingPatchingEnabled(this, false)
        return AdbSetupStatus.Finished(AdbSetupOperation.Revert, true, getString(R.string.adb_setup_revert_done))
    }

    private fun restoreOnStop(manager: AppAdbConnectionManager): AdbSetupStatus.Finished {
        val failure = revertAll(manager)
            ?: return AdbSetupStatus.Finished(AdbSetupOperation.RestoreOnStop, true, getString(R.string.adb_setup_restore_done))
        return AdbSetupStatus.Finished(AdbSetupOperation.RestoreOnStop, false, getString(R.string.adb_setup_restore_failed, failure))
    }

    private fun revertAll(manager: AppAdbConnectionManager): String? {
        val patcher = AdbConfigPatcher(AdbConnectionShell(manager))
        var failure: String? = null
        for (state in AdbPatchStore.loadAll(this)) {
            val result = patcher.revert(state)
            Log.i(TAG, "revert ${state.emulator.prefsId} outcome=${result.outcome} step=${result.failedStep} games=${result.gameSettings.size}")
            if (result.success || result.outcome == AdbCfgOutcome.CfgNotFound) {
                AdbPatchStore.save(this, state.emulator, null)
            } else {
                AdbPatchStore.save(this, state.emulator, state.copy(gameSettings = result.gameSettings))
                if (failure == null) failure = failureMessage(state.emulator, result)
            }
        }
        return failure
    }

    private fun failureMessage(emulator: Emulator, result: AdbCfgResult): String = when (result.outcome) {
        AdbCfgOutcome.EmulatorRunning -> getString(R.string.adb_setup_emulator_running, emulator.displayName)
        AdbCfgOutcome.CfgNotFound -> getString(R.string.adb_setup_cfg_not_found, emulator.displayName)
        else -> getString(R.string.adb_setup_write_failed, emulator.displayName, result.failedStep ?: result.outcome.name)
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

        internal fun canRestoreOnStop(context: Context): Boolean =
            !isRunning() && isWirelessDebuggingOn(context) && AdbPatchStore.wasPaired(context) &&
                AdbPatchStore.loadAll(context).isNotEmpty()

        internal fun restoreOnStop(context: Context) {
            context.startForegroundService(Intent(context, AdbSetupService::class.java).setAction(ACTION_RESTORE_ON_STOP))
        }
    }
}
