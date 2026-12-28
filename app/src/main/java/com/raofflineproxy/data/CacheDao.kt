package com.raofflineproxy.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface CacheDao {
    @Query("SELECT id, cacheKey, sourceRomPath, cachedAt, firstCachedAt FROM api_cache WHERE cacheKey = :key LIMIT 1")
    suspend fun getSummary(key: String): CacheEntrySummary?

    @Query("SELECT substr(responseBody, :offset, :length) FROM api_cache WHERE id = :id LIMIT 1")
    suspend fun getResponseBodyChunkById(id: Long, offset: Int, length: Int): String?

    suspend fun get(key: String): CacheEntry? =
        getSummary(key)?.withResponseBody(this)

    /** Returns the new row id, or -1 when a row with the same key already existed. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entry: CacheEntry): Long

    @Query(
        "UPDATE api_cache SET responseBody = :responseBody, sourceRomPath = COALESCE(:sourceRomPath, sourceRomPath), cachedAt = :cachedAt WHERE cacheKey = :cacheKey"
    )
    suspend fun updateBody(
        cacheKey: String,
        responseBody: String,
        sourceRomPath: String?,
        cachedAt: Long
    )

    suspend fun upsert(entry: CacheEntry) {
        insertIgnore(entry)
        updateBody(entry.cacheKey, entry.responseBody, entry.sourceRomPath, entry.cachedAt)
    }

    // Cached game data and the caching queue are user-owned: they stay until the game is
    // deleted or the cache is cleared. Only incidental proxy responses age out, so scoping the
    // periodic refresh to recently played games can no longer silently delete a library nobody
    // has touched.
    @Query(
        """
        DELETE FROM api_cache
        WHERE cachedAt < :before
          AND cacheKey NOT LIKE 'login2::%'
          AND cacheKey != 'ua::last'
          AND cacheKey NOT LIKE 'patch:%'
          AND cacheKey NOT LIKE 'achievementsets:%'
          AND cacheKey NOT LIKE 'unlocks:%'
          AND cacheKey NOT LIKE 'startsession:%'
          AND cacheKey NOT LIKE 'gameid:%'
          AND cacheKey NOT LIKE 'cachequeue:%'
          AND cacheKey NOT LIKE 'watchfolder:%'
          AND cacheKey NOT LIKE 'watchseen:%'
        """
    )
    suspend fun evictOlderThan(before: Long)

    @Query("SELECT id, cacheKey, sourceRomPath, cachedAt, firstCachedAt FROM api_cache WHERE cacheKey LIKE 'patch:%' ORDER BY firstCachedAt DESC")
    fun observePatchEntrySummaries(): Flow<List<CacheEntrySummary>>

    @Query("SELECT id, cacheKey, sourceRomPath, cachedAt, firstCachedAt FROM api_cache WHERE cacheKey LIKE 'unlocks:%'")
    fun observeUnlockSummaries(): Flow<List<CacheEntrySummary>>

    suspend fun bodyForSummary(summary: CacheEntrySummary): String? =
        summary.withResponseBody(this)?.responseBody

    @Query("SELECT * FROM api_cache WHERE cacheKey LIKE :prefix || '%' ORDER BY cachedAt DESC")
    fun observeByPrefix(prefix: String): Flow<List<CacheEntry>>

    @Query("SELECT id, cacheKey, sourceRomPath, cachedAt, firstCachedAt FROM api_cache WHERE cacheKey LIKE :prefix || '%' ORDER BY cachedAt DESC LIMIT 1")
    suspend fun getSummaryByPrefix(prefix: String): CacheEntrySummary?

    suspend fun getByPrefix(prefix: String): CacheEntry? =
        getSummaryByPrefix(prefix)?.withResponseBody(this)

    @Query("SELECT id, cacheKey, sourceRomPath, cachedAt, firstCachedAt FROM api_cache WHERE cacheKey LIKE :prefix || '%'")
    suspend fun getAllSummariesByPrefix(prefix: String): List<CacheEntrySummary>

    @Query("SELECT cacheKey FROM api_cache WHERE cacheKey LIKE :prefix || '%'")
    suspend fun getKeysByPrefix(prefix: String): List<String>

    @Query("DELETE FROM api_cache WHERE cacheKey LIKE :prefix || '%'")
    suspend fun deleteByKeyPrefix(prefix: String)

    @Query("SELECT COUNT(*) FROM api_cache WHERE cacheKey LIKE :prefix || '%'")
    suspend fun countByPrefix(prefix: String): Int

    @Query("SELECT COUNT(*) FROM api_cache WHERE cacheKey LIKE :prefix || '%'")
    fun observeCountByPrefix(prefix: String): Flow<Int>

    @Query(
        "SELECT id, cacheKey, sourceRomPath, cachedAt, firstCachedAt FROM api_cache WHERE cacheKey LIKE :prefix || '%' ORDER BY firstCachedAt ASC, id ASC LIMIT :limit"
    )
    suspend fun oldestSummariesByPrefix(prefix: String, limit: Int): List<CacheEntrySummary>

    @Query("DELETE FROM api_cache WHERE cacheKey = :key")
    suspend fun deleteByKey(key: String)

    @Query("UPDATE api_cache SET cacheKey = :newKey WHERE cacheKey = :oldKey")
    suspend fun updateCacheKey(oldKey: String, newKey: String)
}

// Bodies of a whole prefix never sit in memory together: thousands of cached games would exceed
// the app's heap, so each entry is loaded only while [action] runs.
internal suspend inline fun CacheDao.forEachEntryByPrefix(prefix: String, action: (CacheEntry) -> Unit) {
    for (summary in getAllSummariesByPrefix(prefix)) {
        summary.withResponseBody(this)?.let { entry -> action(entry) }
    }
}

private const val RESPONSE_BODY_CHUNK_SIZE = 32_768

@PublishedApi
internal suspend fun CacheEntrySummary.withResponseBody(cacheDao: CacheDao): CacheEntry? {
    val responseBody = buildString {
        var sqliteOffset = 1
        while (true) {
            val chunk = cacheDao.getResponseBodyChunkById(id, sqliteOffset, RESPONSE_BODY_CHUNK_SIZE)
                ?: return null
            append(chunk)
            // SQLite counts code points, while String.length counts an emoji as two.
            val chunkCodePoints = chunk.codePointCount(0, chunk.length)
            if (chunkCodePoints < RESPONSE_BODY_CHUNK_SIZE) break
            sqliteOffset += chunkCodePoints
        }
    }
    return toCacheEntry(responseBody)
}
