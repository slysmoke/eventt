package org.eventt.core.cache

import org.eventt.core.database.EsiCacheDao
import org.eventt.core.model.EsiCacheEntry
import org.eventt.core.model.RequestSource
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class CacheState {
    FRESH,
    STALE,
    MISS,
}

data class CacheResult(
    val state: CacheState,
    val data: String? = null,
    val source: RequestSource = RequestSource.SERVER,
    val etag: String? = null,
    val lastModified: String? = null,
)

private data class MemEntry(
    val data: String,
    val expiresAt: Long,
    val etag: String?,
    val lastModified: String?,
)

object EsiCacheManager {
    private const val DEFAULT_TTL_MS = 5 * 60 * 1000L

    // How long a merely-STALE row is kept around after its expiry before cleanupExpired()
    // actually deletes it — long enough that anything still in regular use gets revalidated
    // (extending its expiry via refreshExpiry on a 304) well before this cutoff, short enough
    // that entries nobody's asked for again eventually get purged instead of growing forever.
    private const val CLEANUP_GRACE_MS = 24 * 60 * 60 * 1000L

    // L1 in-memory cache — survives within a single app session. Keys are "$endpoint|$hash".
    private val mem = ConcurrentHashMap<String, MemEntry>()

    // Every path that writes `mem` (and its SQLite row) holds this, so a save, a 304 refresh, an
    // invalidation and a get() filling L1 from L2 can't interleave and leave an old or deleted body
    // in memory. SQLite is single-threaded anyway; a memory hit in get() stays lock-free.
    private val lock = Any()

    // Long-stale entries are pruned from memory while the app runs, at most once a minute -- SQLite
    // (L2) still holds them for the stale/offline fallback, they just stop costing heap.
    private const val MEM_STALE_KEEP_MS = 60 * 60 * 1000L
    private const val MEM_PRUNE_EVERY_MS = 60 * 1000L

    @Volatile
    private var lastMemPrune = 0L

    private val httpDateFallback = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.ENGLISH)

    fun get(
        endpoint: String,
        params: Map<String, String>? = null,
    ): CacheResult {
        val key = "$endpoint|${EsiCacheDao.computeHash(params)}"

        // L1: memory
        mem[key]?.let { return it.toResult() }

        // L2: SQLite -- under the lock, so an invalidation or a newer save can't land between the
        // read and the memory fill and be undone by it.
        val entry =
            synchronized(lock) {
                mem[key]?.let { return it.toResult() }
                EsiCacheDao.get(endpoint, params)?.also { mem[key] = MemEntry(it.data, it.expiresAt, it.etag, it.lastModified) }
            } ?: return CacheResult(CacheState.MISS)
        val state = if (System.currentTimeMillis() < entry.expiresAt) CacheState.FRESH else CacheState.STALE
        return CacheResult(
            state = state,
            data = entry.data,
            source = RequestSource.CACHE,
            etag = entry.etag,
            lastModified = entry.lastModified,
        )
    }

    fun save(
        endpoint: String,
        params: Map<String, String>?,
        data: String,
        expiresAtMs: Long,
        etag: String? = null,
        lastModified: String? = null,
    ) {
        val effectiveExpiry = if (expiresAtMs > 0) expiresAtMs else System.currentTimeMillis() + DEFAULT_TTL_MS
        val hash = EsiCacheDao.computeHash(params)

        synchronized(lock) {
            EsiCacheDao.save(
                EsiCacheEntry(
                    endpoint = endpoint,
                    paramsHash = hash,
                    data = data,
                    expiresAt = effectiveExpiry,
                    etag = etag,
                    lastModified = lastModified,
                ),
            )
            mem["$endpoint|$hash"] = MemEntry(data, effectiveExpiry, etag, lastModified)
        }
        pruneMemory()
    }

    private fun pruneMemory() {
        val now = System.currentTimeMillis()
        if (now - lastMemPrune < MEM_PRUNE_EVERY_MS) return
        lastMemPrune = now
        mem.entries.removeIf { it.value.expiresAt < now - MEM_STALE_KEEP_MS }
    }

    private fun MemEntry.toResult(): CacheResult {
        val state = if (System.currentTimeMillis() < expiresAt) CacheState.FRESH else CacheState.STALE
        return CacheResult(state = state, data = data, source = RequestSource.CACHE, etag = etag, lastModified = lastModified)
    }

    // Called on HTTP 304: bump expiry without re-downloading the body.
    fun refreshExpiry(
        endpoint: String,
        params: Map<String, String>?,
        newExpiresAt: Long,
        etag: String? = null,
        lastModified: String? = null,
    ) {
        val hash = EsiCacheDao.computeHash(params)
        synchronized(lock) {
            EsiCacheDao.refreshExpiry(endpoint, hash, newExpiresAt, etag, lastModified)
            mem.computeIfPresent("$endpoint|$hash") { _, existing ->
                existing.copy(
                    expiresAt = newExpiresAt,
                    etag = etag ?: existing.etag,
                    lastModified = lastModified ?: existing.lastModified,
                )
            }
        }
    }

    fun getExpiry(
        endpoint: String,
        params: Map<String, String>? = null,
    ): Long? {
        val key = "$endpoint|${EsiCacheDao.computeHash(params)}"
        mem[key]?.expiresAt?.let { return it }
        return EsiCacheDao.get(endpoint, params)?.expiresAt
    }

    // The server's own "as of" time for a cached response — lets a caller tell a genuinely newer
    // fetch apart from one that's merely serving (or revalidated into) an older cached snapshot,
    // e.g. one cached response arriving after another that's actually more recent.
    fun getLastModifiedMillis(
        endpoint: String,
        params: Map<String, String>? = null,
    ): Long? {
        val key = "$endpoint|${EsiCacheDao.computeHash(params)}"
        val raw = mem[key]?.lastModified ?: EsiCacheDao.get(endpoint, params)?.lastModified ?: return null
        return parseHttpDate(raw)
    }

    private fun parseHttpDate(raw: String): Long? =
        listOf(DateTimeFormatter.RFC_1123_DATE_TIME, httpDateFallback).firstNotNullOfOrNull { fmt ->
            runCatching { Instant.from(fmt.parse(raw)).toEpochMilli() }.getOrNull()
        }

    /**
     * Local expiry for an `Expires` header, or null when it doesn't parse (HTTP treats that as
     * already expired). With the response's `Date`, the lifetime (Expires - Date) is added to the
     * local clock instead of comparing the server's absolute time with it, so a PC clock that runs
     * fast or slow doesn't make every entry stale on arrival or fresh for too long.
     */
    fun parseExpiresHeader(
        expiresHeader: String,
        dateHeader: String? = null,
    ): Long? {
        val expires = parseHttpDate(expiresHeader) ?: return null
        val date = dateHeader?.let(::parseHttpDate) ?: return expires
        return System.currentTimeMillis() + (expires - date)
    }

    fun parseCacheControl(cacheControl: String): Long? {
        val match = "max-age=(\\d+)".toRegex().find(cacheControl)
        return match?.groupValues?.get(1)?.toLongOrNull()?.let { maxAge ->
            System.currentTimeMillis() + (maxAge * 1000)
        }
    }

    fun cleanupExpired() {
        EsiCacheDao.deleteExpired(System.currentTimeMillis() - CLEANUP_GRACE_MS)
        lastMemPrune = 0L
        pruneMemory()
    }

    fun clearAll() {
        synchronized(lock) {
            EsiCacheDao.clearAll()
            mem.clear()
        }
    }

    // Wipes every cached response (merged + per-page) for one endpoint — both the SQLite (L2)
    // and in-memory (L1) copies — so the next getRaw()/getAllMaps() call for it is forced to hit
    // ESI live instead of serving a response that predates data we already know is more current
    // (e.g. right after importing a Marketlogs export).
    fun invalidateEndpoint(endpoint: String) {
        synchronized(lock) {
            EsiCacheDao.deleteByEndpoint(endpoint)
            mem.keys.removeIf { it.startsWith("$endpoint|") }
        }
    }
}
