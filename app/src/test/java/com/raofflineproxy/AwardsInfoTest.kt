package com.raofflineproxy

import com.raofflineproxy.data.PendingAward
import com.raofflineproxy.service.AWARDS_INFO_VERSION
import com.raofflineproxy.service.PlayingGame
import com.raofflineproxy.service.awardsJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AwardsInfoTest {

    private fun award(id: Int, queuedAt: Long) = PendingAward(
        achievementId = id,
        queryString = "/dorequest.php?r=awardachievement&a=$id&u=player&t=secrettoken&h=0",
        requestBody = "a=$id&u=player&t=secrettoken&h=0&v=abc123",
        userAgent = "rcheevos/11.4.0",
        queuedAt = queuedAt,
        payloadHash = "payloadhash",
        prevHash = "prevhash",
        signature = "signature",
        signedAt = 5L,
        snapshotGameTitle = "Banjo-Kazooie",
        snapshotAchievementTitle = "Jiggy $id",
        snapshotPoints = 10,
        snapshotBadgeUrl = "https://media.retroachievements.org/Badge/$id.png",
        snapshotGameIconUrl = "https://media.retroachievements.org/Images/1.png"
    )

    @Test
    fun awards_neverHandOutTheRequestOrHashChain() {
        val json = awardsJson(PlayingGame(1, "Banjo-Kazooie", 100L), 200L, listOf(award(7, 300L)))
        listOf("secrettoken", "player", "rcheevos", "payloadhash", "prevhash", "signature", "abc123").forEach {
            assertFalse("leaked $it", json.contains(it))
        }
    }

    @Test
    fun awards_listTheDisplayDetails() {
        val json = JSONObject(awardsJson(PlayingGame(1, "Banjo-Kazooie", 100L), 200L, listOf(award(7, 300L))))
        assertEquals(AWARDS_INFO_VERSION, json.getInt("version"))
        val game = json.getJSONObject("game")
        assertEquals(1, game.getInt("id"))
        assertEquals("Banjo-Kazooie", game.getString("title"))
        assertEquals(100L, game.getLong("since"))
        assertEquals(200L, game.getLong("lastActivityAt"))
        val pending = json.getJSONArray("pending").getJSONObject(0)
        assertEquals(7, pending.getInt("achievementId"))
        assertEquals("Jiggy 7", pending.getString("title"))
        assertEquals(10, pending.getInt("points"))
        assertEquals("Banjo-Kazooie", pending.getString("gameTitle"))
        assertEquals(300L, pending.getLong("queuedAt"))
    }

    @Test
    fun awards_noGameAndNothingPending() {
        val json = JSONObject(awardsJson(null, 0L, emptyList()))
        assertTrue(json.isNull("game"))
        assertEquals(0, json.getJSONArray("pending").length())
    }

    @Test
    fun awards_gameTitleNotKnownYet() {
        val json = JSONObject(awardsJson(PlayingGame(1, null, 100L), 0L, emptyList()))
        val game = json.getJSONObject("game")
        assertTrue(game.isNull("title"))
        assertTrue(game.isNull("lastActivityAt"))
    }
}
