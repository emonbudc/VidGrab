package com.vidgrab.app.core.media

import com.vidgrab.app.core.model.DownloadOption
import com.vidgrab.app.core.model.FormatKind
import com.vidgrab.app.core.model.StreamProtocol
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

    /** Next Auto height cap when the network proves it can carry more (applied from the next video). */
    fun steppedUpHeight(currentCap: Int): Int? = when {
        currentCap < 480 -> 480
        currentCap < 720 -> 720
        else -> null
    }

    /**
     * Starting Auto cap from the measured bandwidth (bits/sec, 0 = unknown).
     * A 720p stream needs roughly 2–3 Mbps sustained; starting above what the link
     * carries only buys an early stall, so slow links start light and step up later.
     */
    fun startCapForBandwidth(bitsPerSecond: Long): Int = when {
        bitsPerSecond <= 0 -> 720
        bitsPerSecond < 1_200_000 -> 360
        bitsPerSecond < 2_800_000 -> 480
        else -> 720
    }

    /**
     * Whether recent buffering justifies stepping Auto down: judged by rebuffer time
     * relative to time actually played, so one long stall counts more than brief blips.
     */
    fun shouldStepDown(rebufferMs: Long, playedMs: Long): Boolean =
        rebufferMs >= 4_000 && (playedMs <= 0 || rebufferMs * 100 >= playedMs * 12)

    /**
     * The Auto stream at or below [capHeight]: highest height the cap allows, then the
     * lightest way to carry it — hardware VP9 first (least bitrate), then a single muxed
     * stream (one connection, no merge sync), then separate video+audio; within those,
     * the lowest frame rate (720p60 is roughly double 720p30's bitrate).
     */
    fun chooseAutoOption(
        options: List<DownloadOption>,
        capHeight: Int,
        hardwareVp9: Boolean,
    ): DownloadOption? {
        val candidates = options.filter {
            it.kind == FormatKind.VIDEO && it.protocol == StreamProtocol.HTTP &&
                it.height in 1..capHeight && it.url.isNotBlank()
        }
        if (candidates.isEmpty()) return null
        val height = candidates.maxOf { it.height }
        fun rank(o: DownloadOption): Int {
            val c = o.codec.lowercase()
            val vp9 = c.startsWith("vp9") || c.startsWith("vp09")
            return when {
                vp9 && hardwareVp9 -> 0
                o.audioUrl == null -> 1
                else -> 2
            }
        }
        return candidates.filter { it.height == height }
            .sortedWith(compareBy({ rank(it) }, { if (it.fps > 0) it.fps else 30 }))
            .first()
    }

    /** Coarse bucket for analytics: exact timings never leave the device. */
    fun bucketMs(ms: Long): String = when {
        ms < 0 -> "unknown"
        ms < 1_000 -> "lt1s"
        ms < 3_000 -> "1to3s"
        ms < 6_000 -> "3to6s"
        ms < 12_000 -> "6to12s"
        else -> "gt12s"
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
