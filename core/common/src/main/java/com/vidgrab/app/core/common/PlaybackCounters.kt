package com.vidgrab.app.core.common

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Coarse playback counters shared across modules (UI thumbnail errors, extraction time,
 * prefetch hits/waste, switch gap, player session). Numbers only — never URLs, titles,
 * or anything identifying. The player folds these into one `playback_session` summary
 * per video.
 */
object PlaybackCounters {
    val thumbnailErrors = AtomicInteger(0)
    private val extractionMs = AtomicLong(-1)

    fun recordExtraction(ms: Long) {
        extractionMs.set(ms)
    }

    /** Reads and clears the last extraction time (-1 when none was recorded). */
    fun consumeExtractionMs(): Long = extractionMs.getAndSet(-1)

    fun consumeThumbnailErrors(): Int = thumbnailErrors.getAndSet(0)

    // --- Switch gap: tap/autoplay/swipe → first frame of the next video. ---
    private val switchStartedAtMs = AtomicLong(0)
    private val switchGapMs = AtomicLong(-1)

    /** Call the moment the user (or autoplay) switches to another video. */
    fun markSwitchStart() {
        switchStartedAtMs.set(SystemClock.elapsedRealtime())
    }

    /** Called by the player on the first rendered frame after a switch. */
    fun recordFirstFrameAfterSwitch() {
        val started = switchStartedAtMs.getAndSet(0)
        if (started > 0) switchGapMs.set(SystemClock.elapsedRealtime() - started)
    }

    fun consumeSwitchGapMs(): Long = switchGapMs.getAndSet(-1)

    // --- Prefetch accounting: how often prefetched work was used vs wasted. ---
    private val prefetchDetailsHits = AtomicInteger(0)
    private val prefetchHeadHits = AtomicInteger(0)
    private val prefetchWasteBytes = AtomicLong(0)

    fun recordPrefetchDetailsHit() = prefetchDetailsHits.incrementAndGet()
    fun recordPrefetchHeadHit() = prefetchHeadHits.incrementAndGet()
    fun recordPrefetchWaste(bytes: Long) {
        if (bytes > 0) prefetchWasteBytes.addAndGet(bytes)
    }

    data class PrefetchSummary(val detailsHits: Int, val headHits: Int, val wasteBytes: Long)

    fun consumePrefetchSummary(): PrefetchSummary = PrefetchSummary(
        detailsHits = prefetchDetailsHits.getAndSet(0),
        headHits = prefetchHeadHits.getAndSet(0),
        wasteBytes = prefetchWasteBytes.getAndSet(0),
    )
}
