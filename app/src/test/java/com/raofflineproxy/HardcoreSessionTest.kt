package com.raofflineproxy

import com.raofflineproxy.proxy.SessionOrigins
import com.raofflineproxy.proxy.casualRequest
import com.raofflineproxy.proxy.computeValidationHash
import com.raofflineproxy.proxy.offlineCacheKey
import com.raofflineproxy.proxy.requestGameHash
import com.raofflineproxy.proxy.withHardcoreUnlocks
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardcoreSessionTest {

    @Test
    fun sessionOrigins_unknownSessionIsNotLive() {
        assertFalse(SessionOrigins().isLive("abc"))
        assertFalse(SessionOrigins().isLive(null))
    }

    @Test
    fun sessionOrigins_keepsEachGameApart() {
        val origins = SessionOrigins()
        origins.record("online", live = true)
        origins.record("offline", live = false)

        assertTrue(origins.isLive("ONLINE"))
        assertFalse(origins.isLive("offline"))
    }

    @Test
    fun sessionOrigins_restartingAGameOfflineEndsItsLiveSession() {
        val origins = SessionOrigins()
        origins.record("game", live = true)
        origins.record("game", live = false)

        assertFalse(origins.isLive("game"))
    }

    @Test
    fun sessionOrigins_unknownHashFollowsTheLatestSession() {
        val origins = SessionOrigins()
        origins.record("disc1", live = true)

        assertTrue(origins.isLive("disc2"))
        assertTrue(origins.isLive(null))
    }

    @Test
    fun requestGameHash_readsTheHashFieldOfEachAction() {
        assertEquals("abc", requestGameHash("/dorequest.php", "r=startsession&g=1&h=1&m=abc"))
        assertEquals("abc", requestGameHash("/dorequest.php", "r=ping&g=1&m=Playing&h=1&x=abc"))
        assertNull(requestGameHash("/dorequest.php", "r=postactivity&a=3&m=1"))
    }

    @Test
    fun casualRequest_switchesTheModeAndTheValidationHash() {
        val casual = casualRequest("/dorequest.php", "r=awardachievement&u=user&t=tok&a=42&h=1&m=abc&v=old")

        assertEquals("/dorequest.php", casual.path)
        assertEquals("r=awardachievement&u=user&t=tok&a=42&h=0&m=abc&v=${computeValidationHash(42, "user", 0, 0)}", casual.body)
    }

    @Test
    fun casualRequest_keepsTheUnlockOffset() {
        val casual = casualRequest("/dorequest.php", "r=awardachievement&u=user&a=42&h=1&o=90&v=old")

        assertTrue(casual.body.contains("o=90"))
        assertTrue(casual.body.endsWith("v=${computeValidationHash(42, "user", 0, 90)}"))
    }

    @Test
    fun casualRequest_rewritesQueryParameters() {
        val casual = casualRequest("/dorequest.php?r=awardachievement&u=user&a=42&h=1&v=old", "")

        assertEquals("/dorequest.php?r=awardachievement&u=user&a=42&h=0&v=${computeValidationHash(42, "user", 0, 0)}", casual.path)
        assertEquals("", casual.body)
    }

    @Test
    fun casualRequest_leavesPingWithoutAValidationHash() {
        val casual = casualRequest("/dorequest.php", "r=ping&u=user&g=1&h=1&x=abc")

        assertEquals("r=ping&u=user&g=1&h=0&x=abc", casual.body)
    }

    @Test
    fun withHardcoreUnlocks_marksEveryUnlockAsDone() {
        val session = JSONObject(withHardcoreUnlocks("""{"Success":true,"HardcoreUnlocks":[],"Unlocks":[{"ID":7,"When":1}]}"""))

        assertEquals(7, session.getJSONArray("HardcoreUnlocks").getJSONObject(0).getInt("ID"))
        assertEquals(1, session.getJSONArray("Unlocks").length())
    }

    @Test
    fun offlineCacheKey_readsCasualUnlocksForHardcore() {
        assertEquals("unlocks:5:user:0", offlineCacheKey("/dorequest.php?r=unlocks&g=5&u=User&h=1", ""))
        assertEquals("unlocks:5:user:0", offlineCacheKey("/dorequest.php?r=unlocks&g=5&u=User&h=0", ""))
    }
}
