package com.vidgrab.app.core.media

import java.net.URI

/**
 * Buffering/speed tuning shared by the player.
 *
 * The defaults ExoPlayer ships with wait for ~2.5s of media before starting and only keep ~50s
 * ahead, so on an uneven mobile network playback drains the buffer and stalls again and again.
 * These values start sooner, keep much more ahead once playing, and resume after a stall with
 * less waiting. The back buffer makes short seeks back instant instead of re-buffering.
 */
object PlaybackTuning {
    const val MIN_BUFFER_MS = 15_000
    const val MAX_BUFFER_MS = 90_000
    const val BUFFER_FOR_PLAYBACK_MS = 1_000
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_000
    const val BACK_BUFFER_MS = 30_000

    /** On-disk playback cache cap; LRU eviction keeps the most recently watched media. */
    const val CACHE_MAX_BYTES = 384L * 1024 * 1024

    /** Buffering episodes (after playback has started) before Auto quality steps down one rung. */
    const val BUFFERING_EPISODES_BEFORE_STEP_DOWN = 3

    /** Next Auto height cap after repeated buffering, or null when already at the floor. */
    fun steppedDownHeight(currentCap: Int): Int? = when {
        currentCap > 480 -> 480
        currentCap > 360 -> 360
        else -> null
    }

    /**
     * A stable cache key for signed stream URLs whose query string changes on every extraction.
     * Only googlevideo URLs get a custom key: their host+path is identical for every video, so the
     * `id` and `itag` parameters (which identify the video and format) are kept while expiring
     * signature parameters are dropped. Every other URL returns null and keeps ExoPlayer's default
     * full-URL key, so a tokenised URL from another site can never serve another video's bytes.
     */
    fun cacheKey(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (host != "googlevideo.com" && !host.endsWith(".googlevideo.com")) return null
        val params = uri.rawQuery.orEmpty().split('&')
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
            }
            .filter { (name, _) -> name == "id" || name == "itag" }
            .sortedBy { it.first }
        if (params.none { it.first == "id" }) return null
        return buildString {
            append("gv:").append(uri.path.orEmpty())
            params.forEach { (name, value) -> append('|').append(name).append('=').append(value) }
        }
    }
}
