package com.raofflineproxy.service

import com.raofflineproxy.data.PendingAward
import org.json.JSONArray
import org.json.JSONObject

internal const val AWARDS_INFO_VERSION = 1

/** The game an emulator last told the proxy about, while the proxy runs. */
internal data class PlayingGame(
    val gameId: Int,
    val title: String?,
    val since: Long
)

/**
 * What the `awards` call hands to other apps: the game being played and the achievements waiting
 * to upload. Only the display details the app shows itself go out. A queued award's request
 * (with the user's name and token), its user agent and its hash chain fields never do.
 */
internal fun awardsJson(game: PlayingGame?, lastActivityAt: Long, pending: List<PendingAward>): String =
    JSONObject()
        .put("version", AWARDS_INFO_VERSION)
        .put(
            "game",
            game?.let {
                JSONObject()
                    .put("id", it.gameId)
                    .put("title", it.title ?: JSONObject.NULL)
                    .put("since", it.since)
                    .put("lastActivityAt", lastActivityAt.takeIf { at -> at > 0L } ?: JSONObject.NULL)
            } ?: JSONObject.NULL
        )
        .put(
            "pending",
            JSONArray().apply {
                pending.forEach { award ->
                    put(
                        JSONObject()
                            .put("achievementId", award.achievementId)
                            .put("title", award.snapshotAchievementTitle ?: JSONObject.NULL)
                            .put("points", award.snapshotPoints)
                            .put("gameTitle", award.snapshotGameTitle ?: JSONObject.NULL)
                            .put("badgeUrl", award.snapshotBadgeUrl ?: JSONObject.NULL)
                            .put("gameIconUrl", award.snapshotGameIconUrl ?: JSONObject.NULL)
                            .put("queuedAt", award.queuedAt)
                    )
                }
            }
        )
        .toString()
