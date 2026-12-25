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

    /** Min buffer on a metered/variable link: bank more ahead so a dip drains reserve, not playback. */
    const val MIN_BUFFER_MOBILE_MS = 30_000
    const val MAX_BUFFER_MS = 90_000

    /** Media needed before first frame / after a stall: lower = starts sooner, slightly more stall-prone. */
    const val BUFFER_FOR_PLAYBACK_MS = 700
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 1_500
    const val BACK_BUFFER_MS = 30_000

    /**
     * Min buffer for the current network. Wi-Fi keeps the leaner target so playback does not
     * compete with prefetch/downloads for long; mobile banks double against signal dips.
     * Applied when the player is built, so it reflects the network at first play.
     */
    fun minBufferMs(onWifi: Boolean): Int = if (onWifi) MIN_BUFFER_MS else MIN_BUFFER_MOBILE_MS

    /** On-disk playback cache cap; LRU eviction keeps the most recently watched media. */
    const val CACHE_MAX_BYTES = 512L * 1024 * 1024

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
     * Unknown (first ever play, nothing measured yet) starts at 480 for a fast first
     * frame; a clean watch steps the cap up for the next video ([steppedUpHeight]).
     */
    fun startCapForBandwidth(bitsPerSecond: Long): Int = when {
        bitsPerSecond <= 0 -> 480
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
     * lightest way to carry it — hardware AV1 first (least bitrate), then hardware VP9,
     * then a single muxed stream (one connection, no merge sync), then separate
     * video+audio; within those, the lowest frame rate (720p60 is roughly double
     * 720p30's bitrate).
     *
     * AV1 is only ever chosen with a hardware decoder ([hardwareAv1]): software AV1
     * would trade buffering for battery/heat and dropped frames, so without hardware
     * AV1 options are excluded outright, even if that leaves a lower height.
     *
     * Muxed fast-start: a muxed stream starts on one connection instead of waiting for
     * separate video+audio to both buffer, so when its bitrate is close to the best
     * hardware-codec separate stream's (within [MUXED_BITRATE_TOLERANCE_PERCENT]%, which
     * also covers the separate stream's audio track), the muxed stream wins. When the
     * muxed stream is much heavier (typical 720p AVC vs VP9) the lighter separate
     * stream still wins — fast start is not worth ~double the data/stall risk. Unknown
     * bitrates (0) never trigger the promotion; the codec rank decides as before.
     */
    fun chooseAutoOption(
        options: List<DownloadOption>,
        capHeight: Int,
        hardwareVp9: Boolean,
        hardwareAv1: Boolean = false,
    ): DownloadOption? {
        fun isAv1(o: DownloadOption): Boolean {
            val c = o.codec.lowercase()
            return c.startsWith("av01") || c.startsWith("av1")
        }
        val candidates = options.filter {
            it.kind == FormatKind.VIDEO && it.protocol == StreamProtocol.HTTP &&
                it.height in 1..capHeight && it.url.isNotBlank() &&
                (hardwareAv1 || !isAv1(it))
        }
        if (candidates.isEmpty()) return null
        val height = candidates.maxOf { it.height }
        val atHeight = candidates.filter { it.height == height }
        fun rank(o: DownloadOption): Int {
            val c = o.codec.lowercase()
            val vp9 = c.startsWith("vp9") || c.startsWith("vp09")
            return when {
                isAv1(o) && hardwareAv1 -> 0
                vp9 && hardwareVp9 -> 1
                o.audioUrl == null -> 2
                else -> 3
            }
        }
        val byRank = compareBy<DownloadOption>({ rank(it) }, { if (it.fps > 0) it.fps else 30 })
        val best = atHeight.sortedWith(byRank).first()
        // Muxed promotion: only over a separate hardware-codec stream, only with known
        // bitrates on both sides, and only when the muxed stream is not much heavier.
        if (best.audioUrl != null && rank(best) <= 1 && best.bitrate > 0) {
            val muxed = atHeight.filter { it.audioUrl == null && it.bitrate > 0 }
                .sortedWith(byRank).firstOrNull()
            if (muxed != null &&
                muxed.bitrate * 100 <= best.bitrate * MUXED_BITRATE_TOLERANCE_PERCENT
            ) {
                return muxed
            }
        }
        return best
    }

    /** Muxed may carry up to this % of the separate stream's video bitrate and still win on fast start. */
    const val MUXED_BITRATE_TOLERANCE_PERCENT = 140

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
