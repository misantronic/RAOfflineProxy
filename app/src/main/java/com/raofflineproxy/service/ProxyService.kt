package com.raofflineproxy.service

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.content.edit
import com.raofflineproxy.PrefsConstants
import com.raofflineproxy.ProxyConfigProvider
import com.raofflineproxy.R
import com.raofflineproxy.hasValidatedInternet
import com.raofflineproxy.isValidatedNetwork
import com.raofflineproxy.isRetroAchievementsReachable
import com.raofflineproxy.markRetroAchievementsUnreachable
import com.raofflineproxy.probeRetroAchievements
import com.raofflineproxy.proxyPort
import com.raofflineproxy.data.AppDatabase
import com.raofflineproxy.data.CacheKeys
import com.raofflineproxy.proxyUserAgent
import com.raofflineproxy.proxy.AwardFlusher
import com.raofflineproxy.proxy.CacheQueue
import com.raofflineproxy.proxy.WatchFolders
import com.raofflineproxy.proxy.RateLimitBackoff
import com.raofflineproxy.proxy.GameActivity
import com.raofflineproxy.proxy.ProxyServer
import com.raofflineproxy.proxy.loadLoginCredentials
import com.raofflineproxy.proxy.loadCachedGameRefreshTargets
import com.raofflineproxy.proxy.loadRecentlyPlayedGameIds
import com.raofflineproxy.proxy.loadUserAgent
import com.raofflineproxy.proxy.refreshCachedGameOfflineBundle
import com.raofflineproxy.proxy.RefreshNotificationMode
import com.raofflineproxy.proxy.DrainStop
import com.raofflineproxy.update.AppUpdateNotifier
import com.raofflineproxy.usage.UsageReporter
import com.raofflineproxy.proxy.drainCacheQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "RAProxy/ProxyService"
private const val NOTIFICATION_ID = 1
private const val REFRESH_INTERVAL_MS = 60L * 60 * 1000 // 1 hour
private const val OFFLINE_REPROBE_INTERVAL_MS = 60_000L // self-heal cadence while offline
private const val CACHE_TTL_MS = 60L * 24 * 60 * 60 * 1000 // 60 days
private const val OFFLINE_PING_IDLE_TIMEOUT_MS = 150_000L
private const val ONLINE_REFRESH_IDLE_DELAY_MS = 5L * 60 * 1000
private const val REFRESH_PLAYED_WINDOW_DAYS = 7L
private const val REFRESH_PLAYED_WINDOW_MS = REFRESH_PLAYED_WINDOW_DAYS * 24 * 60 * 60 * 1000
private const val CACHE_QUEUE_POLL_MS = 60_000L
private const val CACHE_QUEUE_RETRY_MS = 5L * 60 * 1000
private const val CACHING_NOTIFICATION_MIN_INTERVAL_MS = 500L
private const val RESTART_DELAY_MS = 5_000L

class ProxyService : Service() {
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var db: AppDatabase
    private lateinit var proxyServer: ProxyServer
    private lateinit var awardFlusher: AwardFlusher
    private lateinit var connectivityManager: ConnectivityManager

    private var hasInternet = false
    @Volatile private var listening = false
    private var networkCallbackRegistered = false
    private var refreshJob: Job? = null
    private var cacheQueueJob: Job? = null
    private var folderWatchJob: Job? = null
    private var cacheQueueRejectedToken: String? = null
    @Volatile private var queueLoginBlocked = false
        set(value) {
            field = value
            publishRuntime()
        }
    private var cachingObserverJob: Job? = null
    @Volatile private var queuedCount = 0
    @Volatile private var nextQueueWindowAt: Long? = null
        set(value) {
            field = value
            CachingNotifications.reportNextQueueBatch(value)
        }
    @Volatile private var lastCachingNotificationAt = 0L
    private var reachabilityWatchdogJob: Job? = null
    private var flushJob: Job? = null
    private var pendingObserverJob: Job? = null
    private var offlineIdleTimeoutJob: Job? = null
    private var pendingCount = 0
    private var cfgCleanupAttempted = false
    @Volatile private var recentGameId: String? = null
    @Volatile private var recentGameTitle: String? = null
    @Volatile private var lastGameActivityAt = 0L
    @Volatile private var lastProxyActivityAt = 0L
    @Volatile private var lastOfflinePingAt = 0L

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshReachability(forceProbe = false)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            refreshReachability(forceProbe = false, capabilities = networkCapabilities)
        }

        override fun onLost(network: Network) {
            refreshReachability(forceProbe = true)
        }
    }

    override fun onCreate() {
        super.onCreate()
        synchronized(runtimeLock) { runningInProcess = true }
        publishRuntime()
        db = AppDatabase.getInstance(this)
        awardFlusher = AwardFlusher(this, db)
        proxyServer = ProxyServer(
            context = this,
            db = db,
            scope = serviceScope,
            port = proxyPort(this),
            isOnline = ::isServerReachable,
            onGameActivity = ::onGameActivity
        )
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!shouldKeepRunning(this)) {
            Log.i(TAG, "Ignoring start request because proxy is not marked active")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        cancelRestart(this)
        createNotificationChannel()
        if (!enterForeground()) {
            setShouldKeepRunning(this, false)
            stopSelf()
            return START_NOT_STICKY
        }

        refreshReachability(forceProbe = true)

        if (!networkCallbackRegistered) {
            connectivityManager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                networkCallback
            )
            networkCallbackRegistered = true
        }

        try {
            proxyServer.start()
        } catch (error: Exception) {
            Log.e(TAG, "Failed to start proxy server: ${error.message}", error)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        listening = true
        publishRuntime()

        if (isServerReachable()) {
            requestFlush()
        }

        if (refreshJob?.isActive != true) {
            refreshJob = serviceScope.launch { periodicRefreshLoop() }
        }

        if (cacheQueueJob?.isActive != true) {
            cacheQueueJob = serviceScope.launch { cacheQueueLoop() }
        }

        if (folderWatchJob?.isActive != true) {
            folderWatchJob = serviceScope.launch { folderWatchLoop() }
        }

        CachingNotifications.clearStandalone(this)
        if (cachingObserverJob?.isActive != true) {
            cachingObserverJob = serviceScope.launch {
                combine(CachingNotifications.progress, CacheQueue.observeCount(db)) { _, count -> count }
                    .collect { count ->
                        queuedCount = count
                        if (count == 0) nextQueueWindowAt = null
                        updateCachingNotification()
                    }
            }
        }

        if (reachabilityWatchdogJob?.isActive != true) {
            reachabilityWatchdogJob = serviceScope.launch { reachabilityWatchdogLoop() }
        }

        if (pendingObserverJob?.isActive != true) {
            pendingObserverJob = serviceScope.launch {
                db.pendingAwardDao().observeByStatus().collect { awards ->
                    val newCount = awards.size
                    if (newCount != pendingCount) {
                        pendingCount = newCount
                        updateNotification()
                    }
                }
            }
        }

        return START_STICKY
    }

    private fun enterForeground(): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        } catch (error: IllegalStateException) {
            if (!isForegroundServiceStartBlocked(error)) throw error
            Log.w(TAG, "Android refused to run the proxy in the foreground; stopping", error)
            return false
        }
        // With battery usage restricted, Android may ignore startForeground() without throwing.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && foregroundServiceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE) {
            Log.w(TAG, "Android ignored the request to run the proxy in the foreground; stopping")
            return false
        }
        return true
    }

    private fun requestFlush() {
        if (flushJob?.isActive == true) return
        flushJob = serviceScope.launch {
            try {
                awardFlusher.flush()
            } finally {
                flushJob = null
            }
        }
    }

    private suspend fun cacheQueueLoop() {
        while (true) {
            val waitMs = try {
                processCacheQueue()
            } finally {
                CacheQueueWakeLock.release()
            }
            awaitNextCacheQueueRound(System.currentTimeMillis() + waitMs)
        }
    }

    /** Waits until [until] on the wall clock, or until something wakes the queue. Coroutine timers
     *  count monotonic time, which stops while the device sleeps, so one long wait started the next
     *  batch late by however long the device had slept. Short slices catch up within a minute of
     *  the device being awake; while it sleeps, [CacheQueueAlarm] wakes it. */
    private suspend fun awaitNextCacheQueueRound(until: Long) {
        while (true) {
            val remaining = until - System.currentTimeMillis()
            if (remaining <= 0) return
            val woken = withTimeoutOrNull(minOf(remaining, CACHE_QUEUE_POLL_MS).milliseconds) {
                cacheQueueWake.receive()
            }
            if (woken != null) return
        }
    }

    /** Drains what the caching budget allows, arms the alarm for the next round and returns how
     *  long to wait before looking again while the device stays awake. */
    private suspend fun processCacheQueue(): Long {
        if (CacheQueue.count(db) == 0) {
            queueLoginBlocked = false
            CacheQueueAlarm.cancel(this)
            return CACHE_QUEUE_POLL_MS
        }
        if (!canWorkOnCacheQueue()) return deferCacheQueueWhileActive()
        val credentials = loadLoginCredentials(db)
        queueLoginBlocked = credentials == null || credentials.token == cacheQueueRejectedToken
        if (credentials == null || queueLoginBlocked) return CACHE_QUEUE_POLL_MS
        val userAgent = proxyUserAgent(loadUserAgent(db))
        CacheQueueWakeLock.hold(this)
        val result = try {
            drainCacheQueue(
                this,
                db,
                credentials,
                userAgent,
                shouldPause = { !canWorkOnCacheQueue() },
                onItem = { current, total, label ->
                    CachingNotifications.reportQueue(CachingProgress(CachingPhase.Caching, current, total, label))
                    updateCachingNotification()
                }
            )
        } finally {
            CachingNotifications.reportQueue(null)
        }
        if (result.stop == DrainStop.AuthRejected) {
            cacheQueueRejectedToken = credentials.token
            queueLoginBlocked = true
        }
        val nextAttemptAt = result.nextAttemptAt
        nextQueueWindowAt = nextAttemptAt
        updateNotification()
        if (result.processed > 0 || nextAttemptAt != null) {
            val nextWindow = nextAttemptAt?.let { ", next window at ${java.text.DateFormat.getTimeInstance().format(java.util.Date(it))}" }
            Log.i(TAG, "Cache queue: processed ${result.processed}, ${CacheQueue.count(db)} left${nextWindow.orEmpty()}")
        }
        return when (result.stop) {
            DrainStop.BudgetExhausted, DrainStop.RateLimited -> {
                val at = nextAttemptAt ?: (System.currentTimeMillis() + CACHE_QUEUE_POLL_MS)
                CacheQueueAlarm.schedule(this, at)
                (at - System.currentTimeMillis()).coerceAtLeast(1_000L)
            }
            DrainStop.Failed -> {
                CacheQueueAlarm.schedule(this, System.currentTimeMillis() + CACHE_QUEUE_RETRY_MS)
                CACHE_QUEUE_RETRY_MS
            }
            DrainStop.Empty -> {
                CacheQueueAlarm.cancel(this)
                CACHE_QUEUE_POLL_MS
            }
            DrainStop.Paused -> deferCacheQueueWhileActive()
            else -> CACHE_QUEUE_POLL_MS
        }
    }

    /** The queue waits while a game is played. The alarm brings it back once the proxy has been
     *  idle long enough, so it still resumes when the device falls asleep right after playing. */
    private fun deferCacheQueueWhileActive(): Long {
        val idleDelayMs = onlineRefreshIdleDelayMs()
        if (idleDelayMs <= 0) return CACHE_QUEUE_POLL_MS
        val resumeAt = maxOf(System.currentTimeMillis() + idleDelayMs, nextQueueWindowAt ?: 0L)
        CacheQueueAlarm.schedule(this, resumeAt)
        if (nextQueueWindowAt != resumeAt) {
            nextQueueWindowAt = resumeAt
            updateNotification()
            Log.i(TAG, "Cache queue deferred while the proxy is active, next attempt at ${java.text.DateFormat.getTimeInstance().format(java.util.Date(resumeAt))}")
        }
        return (resumeAt - System.currentTimeMillis()).coerceAtLeast(1_000L)
    }

    private suspend fun folderWatchLoop() {
        while (true) {
            try {
                watchFoldersOnce()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Watched folder round failed", t)
            }
            withTimeoutOrNull(CACHE_QUEUE_POLL_MS.milliseconds) { folderWatchWake.receive() }
        }
    }

    /** Hashes and queues what watched folders gained since their last scan; the cache queue
     *  then caches it within the budget. Runs as a bulk run so the queue worker doesn't drain
     *  while it is still filling, and stands down whenever a game is being played. */
    private suspend fun watchFoldersOnce() {
        val folders = WatchFolders.due(db, System.currentTimeMillis())
        if (folders.isEmpty() || !canWatchFolders()) return
        val credentials = loadLoginCredentials(db) ?: return
        if (credentials.token == cacheQueueRejectedToken) return
        FolderWatchWakeLock.hold(this)
        try {
            CacheQueue.duringBulkRun {
                for (folder in folders) {
                    if (!canWatchFolders(ignoreBulkRun = true)) break
                    val scan = WatchFolders.scan(this, db, folder, shouldAbort = { !canWatchFolders(ignoreBulkRun = true) })
                    Log.i(
                        TAG,
                        "Watched folder ${folder.name}: " + (scan?.let { "${it.files} file(s), ${it.new} new, ${it.queued} queued" } ?: "unreadable")
                    )
                }
            }
        } finally {
            FolderWatchWakeLock.release()
            wakeCacheQueue()
        }
    }

    private fun canWatchFolders(ignoreBulkRun: Boolean = false): Boolean =
        (ignoreBulkRun || !CacheQueue.bulkRunActive) && isServerReachable() && onlineRefreshIdleDelayMs() <= 0

    private fun canWorkOnCacheQueue(): Boolean =
        !CacheQueue.bulkRunActive && isServerReachable() && onlineRefreshIdleDelayMs() <= 0

    private suspend fun periodicRefreshLoop() {
        while (true) {
            delay(REFRESH_INTERVAL_MS.milliseconds)
            if (!isServerReachable()) continue
            UsageReporter.reportIfDue(this, db)
            AppUpdateNotifier.notifyIfDue(this, connectivityManager)
            RateLimitBackoff.pausedUntil()?.let { until ->
                Log.i(TAG, "Periodic refresh skipped; RetroAchievements rate-limited us until ${java.text.DateFormat.getTimeInstance().format(java.util.Date(until))}")
                continue
            }
            val idleDelayMs = onlineRefreshIdleDelayMs()
            if (idleDelayMs > 0) {
                Log.i(TAG, "Periodic refresh deferred; proxy active recently")
                delay(idleDelayMs.milliseconds)
                if (!isServerReachable() || onlineRefreshIdleDelayMs() > 0) continue
            }
            Log.i(TAG, "Periodic refresh started")
            val credentials = loadLoginCredentials(db)
            if (credentials == null) {
                Log.w(TAG, "Periodic refresh skipped — no credentials")
                continue
            }
            val userAgent = loadUserAgent(db)
            val playedSince = System.currentTimeMillis() - REFRESH_PLAYED_WINDOW_MS
            val recentlyPlayed = loadRecentlyPlayedGameIds(db, playedSince)
            val dueTargets = loadCachedGameRefreshTargets(db, recentlyPlayed)
            val cachedGameCount = db.cacheDao().countByPrefix(CacheKeys.PREFIX_PATCH)
            Log.i(
                TAG,
                "Periodic refresh: ${dueTargets.size} of $cachedGameCount cached game(s) " +
                    "played in the last $REFRESH_PLAYED_WINDOW_DAYS day(s)"
            )
            RateLimitBackoff.background {
                for (target in dueTargets) {
                    if (onlineRefreshIdleDelayMs() > 0) {
                        Log.i(TAG, "Periodic refresh paused; proxy became active")
                        break
                    }
                    if (RateLimitBackoff.pausedUntil() != null) {
                        Log.w(TAG, "Periodic refresh stopped: RetroAchievements answered 429")
                        break
                    }
                    refreshCachedGameOfflineBundle(
                        context = this@ProxyService,
                        target = target,
                        creds = credentials,
                        userAgent = userAgent,
                        db = db,
                        notificationMode = RefreshNotificationMode.Background,
                        cacheImages = false,
                    )
                }
            }
            db.cacheDao().evictOlderThan(System.currentTimeMillis() - CACHE_TTL_MS)
            Log.i(TAG, "Periodic refresh complete")
        }
    }

    private suspend fun reachabilityWatchdogLoop() {
        while (true) {
            delay(OFFLINE_REPROBE_INTERVAL_MS.milliseconds)
            if (isServerReachable()) continue
            refreshReachability(forceProbe = true)
        }
    }

    override fun onDestroy() {
        if (shouldKeepRunning(this)) {
            Log.w(TAG, "Proxy service destroyed unexpectedly; scheduling restart")
            scheduleRestart(this)
        } else {
            revertPatchedCfgIfNeeded()
        }
        synchronized(runtimeLock) {
            runningInProcess = false
            _runtime.value = ServiceRuntime()
        }
        CacheQueueAlarm.cancel(this)
        CacheQueueWakeLock.release()
        FolderWatchWakeLock.release()
        proxyServer.stop()
        // After the server stops, so a request still in flight can't set a game again.
        synchronized(runtimeLock) {
            _playing.value = null
            lastActivityForOthers = 0L
        }
        if (networkCallbackRegistered) {
            runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (shouldKeepRunning(this)) {
            Log.i(TAG, "Task removed; keeping proxy alive and scheduling restart fallback")
            scheduleRestart(this)
        } else {
            Log.i(TAG, "Task removed after explicit stop")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        ensureProxyNotificationChannel(this)
    }

    private fun buildNotification(): Notification {
        val (title, text) = if (isServerReachable())
            getString(R.string.notification_online_title) to getString(R.string.notification_online_text)
        else {
            val offlineText = buildString {
                append(resolveOfflineStatusText())
                if (pendingCount > 0) {
                    append(" · ")
                    append(resources.getQuantityString(R.plurals.notification_pending_awards, pendingCount, pendingCount))
                }
            }
            getString(R.string.notification_offline_title) to offlineText
        }
        val caching = cachingStatus()
        val progress = CachingNotifications.progress.value ?: CachingNotifications.queueProgress.value
        return Notification.Builder(this, PROXY_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(if (caching == null) text else "$text · ${caching.first}")
            .apply {
                if (caching != null) setStyle(Notification.BigTextStyle().bigText("$text\n${caching.second}"))
                if (progress != null) setProgress(progress.total, progress.current, false)
            }
            .setSmallIcon(R.mipmap.ic_notification)
            .setContentIntent(openAppIntent(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    /** Short line for the collapsed notification and a longer one for the expanded view. */
    private fun cachingStatus(): Pair<String, String>? {
        val appProgress = CachingNotifications.progress.value
        val queue = CachingNotifications.queueProgress.value
        val nextWindow = nextQueueWindowAt
        return when {
            appProgress != null -> appProgress.shortText(this) to appProgress.text(this)
            queue != null -> queue.shortText(this) to queue.text(this)
            queuedCount > 0 -> {
                val short = getString(R.string.notification_caching_queue_waiting_short, queuedCount)
                val long = nextWindow?.let {
                    getString(
                        R.string.notification_caching_queue_waiting,
                        queuedCount,
                        java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(it))
                    )
                } ?: short
                short to long
            }
            else -> null
        }
    }

    private fun updateCachingNotification() {
        val now = SystemClock.elapsedRealtime()
        val active = CachingNotifications.progress.value != null || CachingNotifications.queueProgress.value != null
        if (active && now - lastCachingNotificationAt < CACHING_NOTIFICATION_MIN_INTERVAL_MS) return
        lastCachingNotificationAt = now
        updateNotification()
    }

    private val notificationLock = Any()

    private fun updateNotification() {
        // Build and post together: a stale "Offline" built earlier must not be posted after a newer "Online".
        synchronized(notificationLock) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification())
        }
        publishRuntime()
    }

    // Runs on worker threads too: the lock keeps a late publish from undoing onDestroy's reset.
    private fun publishRuntime() = synchronized(runtimeLock) {
        if (!runningInProcess) return
        _runtime.value = ServiceRuntime(running = listening, online = isServerReachable(), queueLoginBlocked = queueLoginBlocked)
    }

    // Same guard as publishRuntime(): once onDestroy has run, a late request can't set a game again.
    private fun publishPlaying(transform: (PlayingGame?) -> PlayingGame?) = synchronized(runtimeLock) {
        if (!runningInProcess) return
        _playing.update(transform)
    }

    private fun onGameActivity(activity: GameActivity) {
        val gameId = activity.gameId
        lastGameActivityAt = System.currentTimeMillis()
        lastProxyActivityAt = lastGameActivityAt
        synchronized(runtimeLock) {
            if (runningInProcess) lastActivityForOthers = lastGameActivityAt
        }
        if (gameId != recentGameId) {
            recentGameId = gameId
            recentGameTitle = null
            val startedAt = lastGameActivityAt
            // A game id that isn't a number isn't a RetroAchievements game: show no game rather than the last one.
            publishPlaying { gameId.toIntOrNull()?.let { PlayingGame(it, null, startedAt) } }
            serviceScope.launch {
                val title = loadCachedGameTitle(gameId)
                if (recentGameId == gameId) {
                    recentGameTitle = title
                    publishPlaying { current -> current?.takeIf { it.gameId.toString() == gameId }?.copy(title = title) ?: current }
                    if (!isServerReachable()) {
                        updateNotification()
                    }
                }
            }
        }

        if (!isServerReachable() && activity.action == "ping") {
            lastOfflinePingAt = lastGameActivityAt
        }

        if (!isServerReachable()) {
            scheduleOfflineIdleTimeout(currentOfflineActivityAt())
            updateNotification()
        }
    }

    private fun resolveOfflineStatusText(): String {
        val lastActivityAt = currentOfflineActivityAt()
        if (lastActivityAt == 0L) return getString(R.string.notification_offline_idle_text)
        if (System.currentTimeMillis() - lastActivityAt > OFFLINE_PING_IDLE_TIMEOUT_MS) {
            recentGameId = null
            recentGameTitle = null
            _playing.value = null
            lastGameActivityAt = 0L
            lastOfflinePingAt = 0L
            return getString(R.string.notification_offline_idle_text)
        }

        val gameTitle = recentGameTitle?.takeIf { it.isNotBlank() }
        return if (gameTitle != null) {
            getString(R.string.notification_offline_active_text, gameTitle)
        } else {
            getString(R.string.notification_offline_text)
        }
    }

    private suspend fun loadCachedGameTitle(gameId: String): String? {
        val patchEntry = db.cacheDao().getByPrefix(CacheKeys.patchPrefix(gameId)) ?: return null
        return runCatching {
            val json = JSONObject(patchEntry.responseBody)
            json.optJSONObject("PatchData")
                ?.optString("Title")
                ?.takeIf { it.isNotBlank() }
                ?: json.optString("Title").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun scheduleOfflineIdleTimeout(expectedActivityAt: Long) {
        if (expectedActivityAt == 0L) return
        offlineIdleTimeoutJob?.cancel()
        offlineIdleTimeoutJob = serviceScope.launch {
            delay(OFFLINE_PING_IDLE_TIMEOUT_MS.milliseconds)
            if (!isServerReachable() && currentOfflineActivityAt() == expectedActivityAt) {
                updateNotification()
            }
        }
    }

    private fun currentOfflineActivityAt(): Long = maxOf(lastGameActivityAt, lastOfflinePingAt)

    private fun isServerReachable(): Boolean = hasInternet && isRetroAchievementsReachable()

    private fun refreshReachability(
        forceProbe: Boolean,
        capabilities: NetworkCapabilities? = null
    ) {
        val validated = capabilities?.let(::isValidatedNetwork)
            ?: hasValidatedInternet(connectivityManager)
        val wasReachable = isServerReachable()
        hasInternet = validated

        if (!validated) {
            markRetroAchievementsUnreachable()
            AwardFlusher.clearSyncError()
        } else {
            val effectiveWasReachable = if (forceProbe) {
                markRetroAchievementsUnreachable()
                updateNotification()
                false
            } else {
                wasReachable
            }
            serviceScope.launch {
                val userAgent = loadUserAgent(db)
                val reachable = probeRetroAchievements(userAgent = userAgent, force = forceProbe)
                val isReachableNow = hasInternet && reachable
                if (isReachableNow && !effectiveWasReachable) {
                    Log.i(TAG, "RetroAchievements reachable")
                    lastOfflinePingAt = 0L
                    offlineIdleTimeoutJob?.cancel()
                    requestFlush()
                    wakeCacheQueue()
                } else if (!isReachableNow && effectiveWasReachable) {
                    Log.i(TAG, "RetroAchievements unreachable")
                    AwardFlusher.clearSyncError()
                    if (recentGameId != null) {
                        scheduleOfflineIdleTimeout(currentOfflineActivityAt())
                    }
                }
                updateNotification()
            }
            return
        }

        if (!isServerReachable() && recentGameId != null) {
            scheduleOfflineIdleTimeout(currentOfflineActivityAt())
        }
        updateNotification()
    }

    private fun onlineRefreshIdleDelayMs(): Long {
        val lastActivityAt = maxOf(lastGameActivityAt, lastProxyActivityAt)
        if (lastActivityAt == 0L) return 0L
        return (ONLINE_REFRESH_IDLE_DELAY_MS - (System.currentTimeMillis() - lastActivityAt)).coerceAtLeast(0L)
    }

    private fun revertPatchedCfgIfNeeded() {
        if (cfgCleanupAttempted) return

        cfgCleanupAttempted = true
        revertPatchedEmulatorConfigs(this)
    }

    companion object {
        private const val RESTART_REQUEST_CODE = 1001

        @Volatile
        private var runningInProcess = false
        private val cacheQueueWake = Channel<Unit>(Channel.CONFLATED)
        private val folderWatchWake = Channel<Unit>(Channel.CONFLATED)
        private val runtimeLock = Any()
        private val _runtime = MutableStateFlow(ServiceRuntime())

        /** What the running service knows that other components can't work out for themselves. */
        val runtime: StateFlow<ServiceRuntime> = _runtime.asStateFlow()

        private val _playing = MutableStateFlow<PlayingGame?>(null)

        /** The game an emulator last told the proxy about, for the `awards` call. */
        internal val playing: StateFlow<PlayingGame?> = _playing.asStateFlow()

        /** When an emulator last talked to the proxy about a game, pings included. */
        @Volatile
        var lastActivityForOthers = 0L
            private set

        fun isRunningInProcess(): Boolean = runningInProcess

        /** Whether the proxy accepts connections, unlike [isRunning], which is also true while
         *  the service is still starting. */
        fun isListening(): Boolean = _runtime.value.running

        fun wakeCacheQueue() {
            cacheQueueWake.trySend(Unit)
        }

        fun wakeFolderWatch() {
            folderWatchWake.trySend(Unit)
        }

        private fun restartPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            RESTART_REQUEST_CODE,
            Intent(context, ProxyRestartReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun shouldKeepRunning(context: Context): Boolean =
            context.getSharedPreferences(PrefsConstants.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(PrefsConstants.KEY_PROXY_SHOULD_BE_RUNNING, false)

        private fun setShouldKeepRunning(context: Context, shouldRun: Boolean) {
            context.getSharedPreferences(PrefsConstants.PREFS_NAME, MODE_PRIVATE)
                .edit { putBoolean(PrefsConstants.KEY_PROXY_SHOULD_BE_RUNNING, shouldRun) }
            ProxyConfigProvider.notifyStatusChanged(context)
        }

        fun scheduleRestart(context: Context, delayMs: Long = RESTART_DELAY_MS) {
            if (!shouldKeepRunning(context)) return

            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            val triggerAtMillis = SystemClock.elapsedRealtime() + delayMs
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAtMillis,
                restartPendingIntent(context)
            )
        }

        fun cancelRestart(context: Context) {
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            alarmManager.cancel(restartPendingIntent(context))
        }

        fun start(context: Context) {
            setShouldKeepRunning(context, true)
            cancelRestart(context)
            context.startForegroundService(Intent(context, ProxyService::class.java))
        }

        fun stop(context: Context) {
            setShouldKeepRunning(context, false)
            cancelRestart(context)
            context.stopService(Intent(context, ProxyService::class.java))
        }

        fun isRunning(context: Context): Boolean {
            if (runningInProcess) return true

            val manager = context.getSystemService(ACTIVITY_SERVICE) as? ActivityManager
                ?: return false

            @Suppress("DEPRECATION")
            return manager.getRunningServices(Int.MAX_VALUE)
                .any { it.service.className == ProxyService::class.java.name }
        }
    }
}

data class ServiceRuntime(
    val running: Boolean = false,
    val online: Boolean = false,
    val queueLoginBlocked: Boolean = false
)
