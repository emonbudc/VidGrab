package com.vidgrab.app.core.data

import com.vidgrab.app.core.common.PlaybackActivity
import com.vidgrab.app.core.model.ItemKind
import com.vidgrab.app.core.model.MediaItem
import com.vidgrab.app.core.model.PrefetchMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Details prefetch for list screens (Phase 3 speed work): the top few visible
 * videos are warmed before the tap, so opening one skips extraction.
 *
 * Scrolling cancels: every new visible set replaces the pending job, and a
 * short settle delay means a fast fling past twenty rows warms none of them —
 * only where the list comes to rest. URLs already requested are not repeated
 * (bounded memory), and a cancelled warm is forgotten so resting on it again
 * retries.
 *
 * Data rules: the user's [PrefetchMode] governs details (Wi-Fi only by
 * default, enforced again inside [MediaRepository.prefetchDetails]). The
 * small stream head on mobile data additionally needs the opt-in
 * `mobileHeadPrefetch` setting, All-networks mode, and an unmetered,
 * non-Data-Saver connection. While a video is playing, list prefetch yields
 * entirely so it never competes with playback.
 */
class ListPrefetchController(
    private val media: MediaRepository,
    private val settings: SettingsRepository,
    private val headPrefetcher: StreamHeadPrefetcher?,
    private val scope: CoroutineScope,
) {
    private var job: Job? = null
    private var lastVisible: List<String> = emptyList()
    private val requested = linkedSetOf<String>()
    private val headRequested = linkedSetOf<String>()

    /** Call with the currently visible items, top first, whenever they change. */
    fun onVisible(items: List<MediaItem>) {
        val urls = items.asSequence()
            .filter { it.kind == ItemKind.VIDEO && !it.isLive && !it.isShort }
            .map { it.url }
            .distinct()
            .take(MAX_VISIBLE)
            .toList()
        if (urls.isEmpty() || urls == lastVisible) return
        lastVisible = urls
        job?.cancel()
        job = scope.launch {
            delay(SETTLE_MS)
            warm(urls)
        }
    }

    private suspend fun warm(urls: List<String>) {
        if (PlaybackActivity.isActive) return
        val prefs = runCatching { settings.current() }.getOrNull() ?: return
        val mode = prefs.prefetchMode
        if (mode == PrefetchMode.OFF) return
        // Not marked requested: joining Wi-Fi and resting here again retries.
        if (mode == PrefetchMode.WIFI_ONLY && !media.isOnWifi()) return
        val top = urls.first()
        // Top item first (details, then its small head), the rest after: the
        // likeliest tap is ready soonest.
        val fresh = urls.filter { it !in requested }
        remember(requested, fresh)
        try {
            if (top in fresh) media.prefetchDetails(listOf(top), mode)
            maybePrefetchMobileHead(top, mode, prefs.mobileHeadPrefetch)
            val rest = fresh - top
            if (rest.isNotEmpty()) media.prefetchDetails(rest, mode)
        } catch (cancelled: CancellationException) {
            // Scrolled away mid-warm: forget the unfinished URLs so resting on
            // them again retries instead of treating them as warmed.
            requested.removeAll(fresh.toSet())
            headRequested.remove(top)
            throw cancelled
        }
    }

    private suspend fun maybePrefetchMobileHead(top: String, mode: PrefetchMode, optedIn: Boolean) {
        val head = headPrefetcher ?: return
        if (!optedIn || mode != PrefetchMode.ALL_NETWORKS) return
        if (media.isOnWifi()) return // Wi-Fi keeps the existing up-next head; no list head bytes.
        if (media.isMeteredOrDataSaver()) return
        if (!headRequested.add(top)) return
        remember(headRequested, emptyList())
        val bytes = runCatching {
            head.prefetchHead(top, MOBILE_HEAD_VIDEO_BYTES, MOBILE_HEAD_AUDIO_BYTES)
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            0L
        }
        media.recordHeadPrefetch(top, bytes)
    }

    private fun remember(set: LinkedHashSet<String>, add: List<String>) {
        set.addAll(add)
        while (set.size > MAX_REMEMBERED) set.remove(set.first())
    }

    private companion object {
        const val MAX_VISIBLE = 3
        const val MAX_REMEMBERED = 60
        /** List must rest this long before warming starts; flings warm nothing. */
        const val SETTLE_MS = 400L
        /** 192 KB video + 64 KB audio = the plan's 256 KB small head. */
        const val MOBILE_HEAD_VIDEO_BYTES = 192_000L
        const val MOBILE_HEAD_AUDIO_BYTES = 64_000L
    }
}
