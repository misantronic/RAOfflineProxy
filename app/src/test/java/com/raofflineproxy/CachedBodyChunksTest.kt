package com.raofflineproxy

import com.raofflineproxy.data.CacheDao
import com.raofflineproxy.data.CacheEntrySummary
import com.raofflineproxy.data.withResponseBody
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class CachedBodyChunksTest {

    @Test
    fun plainBodyLongerThanOneChunk_isReadBackUnchanged() {
        assertReadBackUnchanged("0123456789".repeat(10_000))
    }

    @Test
    fun emojiInFirstChunk_doesNotDropCharactersAtTheChunkBorder() {
        assertReadBackUnchanged("⚾🏫😀" + "0123456789".repeat(10_000))
    }

    @Test
    fun emojiInEveryChunk_isReadBackUnchanged() {
        assertReadBackUnchanged("abc😀defg".repeat(20_000))
    }

    @Test
    fun emojiAcrossTheChunkBorder_isReadBackUnchanged() {
        assertReadBackUnchanged("a".repeat(32_767) + "😀" + "b".repeat(40_000))
    }

    @Test
    fun bodyOfExactlyOneChunk_isReadBackUnchanged() {
        assertReadBackUnchanged("😀" + "a".repeat(32_767))
    }

    private fun assertReadBackUnchanged(body: String) {
        val summary = CacheEntrySummary(id = 1, cacheKey = "achievementsets:hash:user", cachedAt = 0, firstCachedAt = 0)
        val entry = runBlocking { summary.withResponseBody(daoWithBody(body)) }
        assertEquals(body, entry?.responseBody)
    }

    private fun daoWithBody(body: String): CacheDao = Proxy.newProxyInstance(
        CacheDao::class.java.classLoader,
        arrayOf(CacheDao::class.java)
    ) { _, method, args ->
        check(method.name == "getResponseBodyChunkById") { "Unexpected call: ${method.name}" }
        sqliteSubstr(body, offset = args[1] as Int, length = args[2] as Int)
    } as CacheDao

    // SQLite's substr counts code points, so an emoji is one character here and two in Kotlin.
    private fun sqliteSubstr(text: String, offset: Int, length: Int): String {
        val codePoints = text.codePoints().toArray()
        val start = (offset - 1).coerceAtMost(codePoints.size)
        val end = (start + length).coerceAtMost(codePoints.size)
        return String(codePoints, start, end - start)
    }
}
