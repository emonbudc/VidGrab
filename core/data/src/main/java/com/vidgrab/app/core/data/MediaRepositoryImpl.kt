package com.vidgrab.app.core.data

import android.util.LruCache
import com.vidgrab.app.core.common.BrowserSession
import com.vidgrab.app.core.extractor.AccountFeed
import com.vidgrab.app.core.extractor.ExtractedPage
import com.vidgrab.app.core.extractor.MediaExtractor
import com.vidgrab.app.core.extractor.UniversalExtractor
import com.vidgrab.app.core.model.FormatKind
import com.vidgrab.app.core.model.ItemKind
import com.vidgrab.app.core.model.MediaItem
import com.vidgrab.app.core.model.Page
import com.vidgrab.app.core.model.SearchFilter
import com.vidgrab.app.core.model.StreamProtocol
import com.vidgrab.app.core.model.VideoDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

internal class MediaRepositoryImpl(
    private val extractor: MediaExtractor,
    private val universal: UniversalExtractor? = null,
    private val accountFeed: AccountFeed? = null,
    private val context: android.content.Context? = null,
) : MediaRepository {
    // Stream URLs expire after a few hours; keep details briefly so back/forward navigation is instant.
    private val detailsCache = LruCache<String, Pair<Long, VideoDetails>>(50)

    // Prefetch accounting (canonical video key -> warmed-at / head bytes): a details()
    // call for a warmed video is a hit; entries nobody played within the cache lifetime
    // are waste. Numbers only, folded into playback metrics via PlaybackCounters.
    private val prefetchedDetailsAt = mutableMapOf<String, Long>()
    private val prefetchedHeadBytes = mutableMapOf<String, Pair<Long, Long>>()

    override suspend fun suggestions(query: String) = extractor.suggestions(query)
    // YouTube sometimes lists the same video twice in one page; the lists key items by URL, so duplicates go here.
    override suspend fun search(query: String, filter: SearchFilter, page: Any?): Page<MediaItem> {
        val feed = accountFeed
        if (feed != null) {
            if (feed.ownsSearch(page)) {
                if (!feed.isAvailable) return Page(emptyList(), null)
                return (feed.search(query, filter, page) ?: Page(emptyList(), null)).distinct()
            }
            if (page == null && feed.isAvailable) {
                val accountPage = try {
                    feed.search(query, filter, null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
                if (accountPage != null && (accountPage.items.isNotEmpty() || accountPage.nextPage != null)) {
                    return accountPage.distinct()
                }
            }
        }
        return extractor.search(query, filter, page).distinct()
    }
    override suspend fun discover(page: Any?) = extractor.discover(page).distinct()
    override suspend fun comments(url: String, page: Any?) = extractor.comments(url, page)
    override suspend fun channel(url: String, page: Any?) = extractor.channel(url, page).let { it.copy(videos = it.videos.distinct()) }
    override suspend fun playlist(url: String, page: Any?) = extractor.playlist(url, page).let { it.copy(videos = it.videos.distinct()) }
    override fun canExtract(url: String) = extractor.canHandle(url)
    override fun linkKind(url: String) = extractor.linkKind(url)

    private fun cacheKeyFor(url: String) =
        "${com.vidgrab.app.core.common.Urls.canonicalVideoKey(url)}#${BrowserSession.sessionKey(url)}"

    override fun invalidateDetails(url: String) {
        val key = cacheKeyFor(url)
        detailsCache.remove(key)
        // A refused stream (403/expired) must not be resurrected from disk on
        // the next play: invalidation drops both layers, recovery re-extracts.
        runCatching { diskFile(key)?.delete() }
    }

    // --- On-disk details cache (Phase 1): stream URLs survive an app restart
    // while their signed expiry allows, so a replay is instant instead of a
    // fresh ~2.5s extraction. Headers are never written (they can carry
    // cookies); a stream that needed them fails over to re-extraction on 403.
    private val diskJson = Json { ignoreUnknownKeys = true }
    private val diskScope = CoroutineScope(Dispatchers.IO)

    private fun diskDir(): File? = context?.cacheDir?.let { File(it, "details-cache") }

    private fun diskFile(cacheKey: String): File? {
        val dir = diskDir() ?: return null
        val name = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$name.json")
    }

    private fun VideoDetails.streamUrls(): List<String?> =
        listOf(playbackUrl, audioPlaybackUrl, hlsUrl, dashUrl) +
            options.flatMap { listOf(it.url, it.audioUrl) }

    private suspend fun readDiskDetails(cacheKey: String, now: Long): Pair<Long, VideoDetails>? {
        val file = diskFile(cacheKey) ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                if (!file.isFile) return@withContext null
                val entry = diskJson.decodeFromString<DiskEntry>(file.readText())
                val d = entry.details
                if (!d.hasPlayableStream() ||
                    !com.vidgrab.app.core.common.DetailsCachePolicy.isFresh(entry.storedAt, d.streamUrls(), now)
                ) {
                    file.delete()
                    null
                } else {
                    // Memory timestamp capped so its 30-min TTL never
                    // outlives the signed URLs it is serving.
                    val expiry = com.vidgrab.app.core.common.DetailsCachePolicy
                        .earliestExpiryMs(d.streamUrls())
                    val memoryAt = if (expiry == null) now else minOf(
                        now,
                        expiry - com.vidgrab.app.core.common.DetailsCachePolicy.EXPIRY_MARGIN_MS - CACHE_MS,
                    )
                    memoryAt to d
                }
            }.getOrNull()
        }
    }

    /** Fire-and-forget: writing the entry must never delay the play it came from. */
    private fun writeDiskDetails(cacheKey: String, details: VideoDetails, now: Long) {
        if (!details.hasPlayableStream()) return
        val file = diskFile(cacheKey) ?: return
        diskScope.launch {
            runCatching {
                file.parentFile?.mkdirs()
                val entry = DiskEntry(now, details.copy(headers = emptyMap()))
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(diskJson.encodeToString(entry))
                if (!tmp.renameTo(file)) {
                    file.writeText(diskJson.encodeToString(entry))
                    tmp.delete()
                }
                pruneDiskCache()
            }
        }
    }

    private fun pruneDiskCache() {
        val files = diskDir()?.listFiles()?.filter { it.isFile } ?: return
        val cutoff = System.currentTimeMillis() - com.vidgrab.app.core.common.DetailsCachePolicy.DISK_MAX_AGE_MS
        files.filter { it.lastModified() < cutoff }.forEach { it.delete() }
        files.filter { it.exists() }
            .sortedByDescending { it.lastModified() }
            .drop(DISK_MAX_ENTRIES)
            .forEach { it.delete() }
    }

    @Serializable
    private data class DiskEntry(val storedAt: Long, val details: VideoDetails)

    // The fast path always leads (v1.3.4 behaviour). v1.3.5 remembered a
    // yt-dlp win and let it lead next time, making every later play wait on
    // the slow extractor first — part of the infinite-loading regression.
    // yt-dlp joins on genuine delay (1s, Phase 1) or failure/403. Measured
    // median extraction is ~2.5s, so the hedge now starts on most cold
    // plays; the loser is cancelled and never joined (see hedgedRace), and
    // the timings screen shows whether yt-dlp wins often enough to keep it.
    private fun preferredPath(): com.vidgrab.app.core.common.ExtractionPath =
        com.vidgrab.app.core.common.ExtractionPath.PRIMARY

    private fun rememberWinner(path: com.vidgrab.app.core.common.ExtractionPath) {
        // Kept for metrics continuity; deliberately does not change who leads.
        context?.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            ?.edit()?.putString(KEY_PREFERRED_PATH, path.name)?.apply()
    }

    override suspend fun details(url: String, forceRefresh: Boolean, hedge: Boolean): VideoDetails {
        val now = System.currentTimeMillis()
        val cacheKey = cacheKeyFor(url)
        if (forceRefresh) {
            detailsCache.remove(cacheKey)
            runCatching { diskFile(cacheKey)?.delete() }
        }
        sweepPrefetchWaste(now)
        if (!forceRefresh) detailsCache.get(cacheKey)?.let { (at, d) ->
            if (now - at < CACHE_MS) {
                val key = com.vidgrab.app.core.common.Urls.canonicalVideoKey(url)
                synchronized(prefetchedDetailsAt) {
                    if (prefetchedDetailsAt.remove(key) != null) {
                        com.vidgrab.app.core.common.PlaybackCounters.recordPrefetchDetailsHit()
                    }
                }
                synchronized(prefetchedHeadBytes) {
                    if (prefetchedHeadBytes.remove(key) != null) {
                        com.vidgrab.app.core.common.PlaybackCounters.recordPrefetchHeadHit()
                    }
                }
                com.vidgrab.app.core.common.PlaybackTiming.lastPath = "cache"
                return d
            }
        }
        if (!forceRefresh) readDiskDetails(cacheKey, now)?.let { (storedAt, d) ->
            detailsCache.put(cacheKey, storedAt to d)
            com.vidgrab.app.core.common.PlaybackTiming.lastPath = "disk-cache"
            return d
        }
        val details = if (hedge && universal != null && BrowserSession.isYouTubeHost(url)) {
            // Hedged parallel extraction (owner's design): the fast path starts
            // alone; yt-dlp joins only if no playable link arrived within
            // 1s or the first path failed/was refused. First playable wins,
            // the loser is cancelled, and the winner leads next time. A normal
            // fast play still costs exactly one request.
            val result = com.vidgrab.app.core.common.hedgedRace(
                primary = { extractor.details(url) },
                secondary = {
                    universal.extract(url, BrowserSession.headers(url))?.toVideoDetails(url)
                        ?: throw IllegalStateException("yt-dlp produced no playable stream")
                },
                hedgeDelayMs = HEDGE_DELAY_MS,
                preferred = preferredPath(),
                isPlayable = { it.hasPlayableStream() },
            )
            com.vidgrab.app.core.common.PlaybackCounters.recordHedge(result.winner, result.hedged)
            com.vidgrab.app.core.common.PlaybackTiming.lastPath =
                if (result.winner == com.vidgrab.app.core.common.ExtractionPath.SECONDARY) "ytdlp" else "newpipe"
            rememberWinner(result.winner)
            result.value
        } else {
            com.vidgrab.app.core.common.PlaybackTiming.lastPath = "extractor"
            extractor.details(url)
        }
        return details.copy(related = details.related.distinctBy { i -> i.url })
            .also {
                detailsCache.put(cacheKey, now to it)
                writeDiskDetails(cacheKey, it, now)
            }
    }

    override suspend fun prefetchDetails(
        urls: List<String>,
        mode: com.vidgrab.app.core.model.PrefetchMode,
    ): List<String> {
        if (mode == com.vidgrab.app.core.model.PrefetchMode.OFF) return emptyList()
        if (mode == com.vidgrab.app.core.model.PrefetchMode.WIFI_ONLY && !isOnWifi()) return emptyList()
        val warmed = mutableListOf<String>()
        for (u in urls) {
            try {
                details(u, hedge = false)
                synchronized(prefetchedDetailsAt) {
                    prefetchedDetailsAt[com.vidgrab.app.core.common.Urls.canonicalVideoKey(u)] =
                        System.currentTimeMillis()
                }
                warmed += u
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Prefetch is best-effort; a failure here must never surface.
            }
        }
        return warmed
    }

    override fun recordHeadPrefetch(url: String, bytes: Long) {
        if (bytes <= 0) return
        synchronized(prefetchedHeadBytes) {
            prefetchedHeadBytes[com.vidgrab.app.core.common.Urls.canonicalVideoKey(url)] =
                System.currentTimeMillis() to bytes
        }
    }

    /** Prefetched work nobody played within the details-cache lifetime counts as waste. */
    private fun sweepPrefetchWaste(now: Long) {
        synchronized(prefetchedDetailsAt) {
            prefetchedDetailsAt.entries.removeAll { now - it.value > CACHE_MS }
        }
        synchronized(prefetchedHeadBytes) {
            val expired = prefetchedHeadBytes.entries.filter { now - it.value.first > CACHE_MS }
            expired.forEach { (key, v) ->
                prefetchedHeadBytes.remove(key)
                com.vidgrab.app.core.common.PlaybackCounters.recordPrefetchWaste(v.second)
            }
        }
    }

    override fun isOnWifi(): Boolean {
        val cm = context?.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    override fun isMeteredOrDataSaver(): Boolean {
        val cm = context?.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        // Data Saver on (and this app not whitelisted): no speculative bytes at all.
        if (cm.restrictBackgroundStatus ==
            android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        ) return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return true
        return !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private class ShortsCursor(
        var accountPage: Any? = null,
        var accountDone: Boolean = false,
        var queryIndex: Int = 0,
        var searchPage: Any? = null,
        val seen: MutableSet<String> = mutableSetOf(),
    )

    /**
     * Shorts for the swipe feed. Signed in, the account home feed already carries Shorts
     * shelves; signed out, rotating "#shorts" searches filtered to short-form items fill
     * the feed. Each call gathers at least a screenful when the source allows.
     */
    override suspend fun shorts(page: Any?): Page<MediaItem> {
        val cursor = page as? ShortsCursor ?: ShortsCursor()
        val out = mutableListOf<MediaItem>()
        fun take(items: List<MediaItem>) {
            items.filter { it.kind == ItemKind.VIDEO && !it.isLive && (it.isShort || it.durationSec in 1..60) }
                .forEach { item ->
                    val key = com.vidgrab.app.core.common.Urls.canonicalVideoKey(item.url)
                    if (cursor.seen.add(key)) out += if (item.isShort) item else item.copy(isShort = true)
                }
        }
        var attempts = 0
        while (out.size < SHORTS_PAGE_MIN && attempts < 4) {
            attempts++
            val feed = accountFeed
            if (!cursor.accountDone && feed != null && feed.isAvailable) {
                val accountPage = try {
                    feed.home(cursor.accountPage)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
                if (accountPage == null) {
                    cursor.accountDone = true
                } else {
                    take(accountPage.items)
                    cursor.accountPage = accountPage.nextPage
                    if (accountPage.nextPage == null) cursor.accountDone = true
                    continue
                }
            }
            if (cursor.queryIndex >= SHORTS_QUERIES.size && cursor.searchPage == null) break
            val query = SHORTS_QUERIES[cursor.queryIndex % SHORTS_QUERIES.size]
            val result = try {
                search(query, SearchFilter.VIDEOS, cursor.searchPage)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            } ?: break
            take(result.items)
            cursor.searchPage = result.nextPage
            if (result.nextPage == null) {
                cursor.queryIndex++
                if (cursor.queryIndex >= SHORTS_QUERIES.size) break
            }
        }
        val more = !cursor.accountDone || cursor.queryIndex < SHORTS_QUERIES.size
        return Page(out, if (more) cursor else null)
    }

    override suspend fun related(url: String): List<MediaItem>? {
        val feed = accountFeed ?: return null
        if (!feed.isAvailable || !BrowserSession.isYouTubeHost(url)) return null
        return feed.related(url)?.takeIf { it.isNotEmpty() }
    }

    override suspend fun relatedPage(url: String, page: Any?): Page<MediaItem>? {
        val feed = accountFeed ?: return null
        if (!feed.isAvailable || !BrowserSession.isYouTubeHost(url)) return null
        return feed.relatedPage(url, page)
    }

    private class RelatedCursor(
        var accountPage: Any? = null,
        var accountDone: Boolean = false,
        val seedQueue: ArrayDeque<String> = ArrayDeque(),
        val seen: MutableSet<String> = mutableSetOf(),
    )

    override suspend fun relatedMore(url: String, page: Any?, seeds: List<String>): Page<MediaItem> {
        val cursor = page as? RelatedCursor ?: RelatedCursor(accountPage = page).also { c ->
            c.seen += com.vidgrab.app.core.common.Urls.canonicalVideoKey(url)
            seeds.forEach { seed ->
                if (c.seen.add(com.vidgrab.app.core.common.Urls.canonicalVideoKey(seed))) {
                    c.seedQueue.addLast(seed)
                }
            }
        }
        val out = mutableListOf<MediaItem>()
        fun take(items: List<MediaItem>) {
            items.filter { it.kind == ItemKind.VIDEO && !it.isLive }.forEach { item ->
                if (cursor.seen.add(com.vidgrab.app.core.common.Urls.canonicalVideoKey(item.url))) {
                    out += item
                    if (cursor.seedQueue.size < 60) cursor.seedQueue.addLast(item.url)
                }
            }
        }
        var attempts = 0
        // Duplicate-only pages must not end the list: keep pulling (account
        // continuation, then seed expansion) until fresh items land or every
        // source is genuinely exhausted. The old 4-attempt cap returned an
        // empty page that the UI never re-requested — scroll looked finished.
        while (out.size < RELATED_PAGE_MIN && attempts < 16) {
            attempts++
            if (!cursor.accountDone) {
                val accountPage = try {
                    relatedPage(url, cursor.accountPage)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
                if (accountPage == null || accountPage.items.isEmpty()) {
                    // Continuation failed or ran dry: seed expansion starts now,
                    // in this same call, instead of returning an empty page.
                    cursor.accountDone = true
                } else {
                    take(accountPage.items)
                    cursor.accountPage = accountPage.nextPage
                    if (accountPage.nextPage == null) cursor.accountDone = true
                    continue
                }
            }
            val seed = cursor.seedQueue.removeFirstOrNull() ?: break
            val seedDetails = try {
                details(seed, hedge = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            } ?: continue
            take(seedDetails.related)
        }
        val more = !cursor.accountDone || cursor.seedQueue.isNotEmpty()
        return Page(out, if (more) cursor else null)
    }

    private fun VideoDetails.hasPlayableStream(): Boolean =
        playbackUrl != null || hlsUrl != null || dashUrl != null || audioPlaybackUrl != null ||
            options.any { it.url.isNotBlank() }

    private fun Page<MediaItem>.distinct() = copy(items = items.distinctBy { it.url })

    private fun ExtractedPage.toVideoDetails(url: String, related: List<MediaItem> = emptyList()): VideoDetails {
        val videos = options.filter { it.kind == FormatKind.VIDEO }
        // Prefer muxed streams: the player only auto-merges video+audio at 360–720p.
        val playback = videos.firstOrNull { it.protocol == StreamProtocol.HTTP && it.audioUrl == null }
            ?: videos.firstOrNull { it.protocol == StreamProtocol.HTTP && it.height in 361..720 }
            ?: videos.firstOrNull { it.protocol == StreamProtocol.HTTP }
        return VideoDetails(
            item = MediaItem(
                url = url,
                title = title,
                thumbnail = com.vidgrab.app.core.common.Urls.thumbnailOrFallback(url, thumbnail),
                durationSec = durationSec?.toLong() ?: -1,
                isShort = com.vidgrab.app.core.common.Urls.isShortsUrl(url),
                kind = ItemKind.VIDEO,
            ),
            description = "",
            tags = emptyList(),
            likeCount = -1,
            subscriberCount = -1,
            uploadDate = null,
            playbackUrl = playback?.url,
            playbackMime = null,
            hlsUrl = videos.firstOrNull { it.protocol == StreamProtocol.HLS }?.url,
            dashUrl = null,
            audioPlaybackUrl = playback?.audioUrl
                ?: options.firstOrNull { it.kind == FormatKind.AUDIO && it.protocol == StreamProtocol.HTTP }?.url,
            options = options,
            related = related,
            commentsUrl = null,
            subtitles = subtitles,
            headers = headers,
        )
    }

    private companion object {
        const val CACHE_MS = 30 * 60 * 1000L
        const val SHORTS_PAGE_MIN = 10
        const val RELATED_PAGE_MIN = 10
        const val HEDGE_DELAY_MS = 1_000L
        const val DISK_MAX_ENTRIES = 50
        const val PREFS = "vidgrab_extraction"
        const val KEY_PREFERRED_PATH = "preferred_path"
        val SHORTS_QUERIES = listOf("#shorts", "funny shorts", "viral shorts", "bangla shorts")
    }
}
