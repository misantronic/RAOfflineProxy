package com.raofflineproxy.proxy

import com.raofflineproxy.data.CacheKeys
import com.raofflineproxy.extractFormParam
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Remembers whether RetroAchievements itself started each game session. Only those sessions may
 *  earn hardcore; one that is unknown, for example after a proxy restart, counts as started offline. */
internal class SessionOrigins {
    private val liveByGameHash = ConcurrentHashMap<String, Boolean>()
    @Volatile private var latestIsLive = false

    fun record(gameHash: String?, live: Boolean) {
        normalize(gameHash)?.let { liveByGameHash[it] = live }
        latestIsLive = live
    }

    // Swapping discs changes the hash without a new session, so an unknown hash follows the latest one.
    fun isLive(gameHash: String?): Boolean =
        normalize(gameHash)?.let { liveByGameHash[it] } ?: latestIsLive

    private fun normalize(gameHash: String?): String? =
        gameHash?.lowercase()?.takeIf { it.isNotEmpty() }
}

internal data class ApiRequest(val path: String, val body: String)

internal fun requestGameHash(path: String, body: String): String? =
    when (proxyExtractAction(path, body)) {
        "ping" -> proxyExtractParam("x", path, body)
        "postactivity" -> null
        else -> proxyExtractParam("m", path, body)
    }

/** The same request in casual mode, with the validation hash recomputed to match. */
internal fun casualRequest(path: String, body: String): ApiRequest {
    val casual = ApiRequest(path, body).replaceParam("h", "0")
    val achievementId = proxyExtractParam("a", path, body)?.toIntOrNull() ?: return casual
    val user = proxyExtractParam("u", path, body) ?: return casual
    val offsetSeconds = proxyExtractParam("o", path, body)?.toLongOrNull() ?: 0L
    return casual.replaceParam("v", computeValidationHash(achievementId, user, 0, offsetSeconds))
}

private fun ApiRequest.replaceParam(name: String, value: String): ApiRequest {
    val query = path.substringAfter('?', "")
    return when {
        extractFormParam(query, name) != null ->
            copy(path = "${path.substringBefore('?')}?${replaceOrAppendFormParam(query, name, value)}")
        extractFormParam(body, name) != null -> copy(body = replaceOrAppendFormParam(body, name, value))
        else -> this
    }
}

/** A session served offline is recorded as casual, so everything already unlocked counts as done
 *  in hardcore too. Otherwise the emulator would trigger all of it again. */
internal fun withHardcoreUnlocks(startSessionBody: String): String = runCatching {
    val session = JSONObject(startSessionBody)
    session.put("HardcoreUnlocks", session.optJSONArray("Unlocks") ?: JSONArray()).toString()
}.getOrDefault(startSessionBody)

/** Only casual unlocks are cached, so a hardcore lookup reads those. */
internal fun offlineCacheKey(path: String, body: String): String {
    if (proxyExtractAction(path, body) != "unlocks" || !proxyIsHardcoreRequest(path, body)) return proxyCacheKey(path, body)
    val gameId = proxyExtractParam("g", path, body).orEmpty()
    val user = proxyExtractParam("u", path, body).orEmpty()
    return CacheKeys.unlocks(gameId, user)
}
