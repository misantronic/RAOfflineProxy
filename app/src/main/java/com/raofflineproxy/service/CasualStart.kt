package com.raofflineproxy.service

import android.content.Context
import android.net.ConnectivityManager
import android.os.Looper
import com.raofflineproxy.hasValidatedInternet
import com.raofflineproxy.isRetroAchievementsReachable
import com.raofflineproxy.probeRetroAchievements
import kotlin.concurrent.thread

private const val MAIN_THREAD_PROBE_TIMEOUT_MS = 3_000L

/** Hardcore only counts online. When the proxy starts without a connection to RetroAchievements,
 *  the emulators are switched to casual until it stops; otherwise the player's setting stays.
 *  Decided once per start, so a slow or changing connection can't treat emulators differently. */
internal object CasualStart {
    @Volatile var isForced = true
        private set

    fun decide(context: Context) {
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
        isForced = !hasValidatedInternet(connectivityManager) || !canReachRetroAchievements()
    }

    // Boot starts the proxy on the main thread, where Android forbids network calls.
    private fun canReachRetroAchievements(): Boolean {
        if (!Looper.getMainLooper().isCurrentThread) return probeRetroAchievements()
        thread(name = "raproxy-start-probe") { probeRetroAchievements() }.join(MAIN_THREAD_PROBE_TIMEOUT_MS)
        return isRetroAchievementsReachable()
    }
}
