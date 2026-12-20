package com.vidgrab.app.core.common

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
        switchStartedAtMs.set(System.nanoTime() / 1_000_000)
    }

    /** Called by the player on the first rendered frame after a switch. */
    fun recordFirstFrameAfterSwitch() {
        val started = switchStartedAtMs.getAndSet(0)
        if (started > 0) switchGapMs.set(System.nanoTime() / 1_000_000 - started)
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

    // --- Loading UX: how often a spinner actually showed, and for how long. ---
    private val spinnerShown = AtomicInteger(0)
    private val spinnerMs = AtomicLong(0)
    private val spinnerFlickers = AtomicInteger(0)

    /** One spinner episode ended; [shownMs] under the minimum-visible floor is a flicker. */
    fun recordSpinnerEpisode(shownMs: Long) {
        if (shownMs <= 0) return
        spinnerShown.incrementAndGet()
        spinnerMs.addAndGet(shownMs)
        if (shownMs < LoadingStages.SPINNER_MIN_VISIBLE_MS) spinnerFlickers.incrementAndGet()
    }

    // --- Hedged extraction + HTTP 403 recovery. ---
    private val hedgeStarted = AtomicInteger(0)
    private val hedgeSecondaryWins = AtomicInteger(0)
    private val http403 = AtomicInteger(0)
    private val recoverySuccess = AtomicInteger(0)
    private val recoveryFailure = AtomicInteger(0)

    fun recordHedge(winner: ExtractionPath, hedged: Boolean) {
        if (hedged) hedgeStarted.incrementAndGet()
        if (winner == ExtractionPath.SECONDARY) hedgeSecondaryWins.incrementAndGet()
    }

    fun recordHttp403() = http403.incrementAndGet()
    fun recordRecovery(success: Boolean) =
        if (success) recoverySuccess.incrementAndGet() else recoveryFailure.incrementAndGet()

    data class LoadingSummary(
        val spinnerShown: Int,
        val spinnerMs: Long,
        val spinnerFlickers: Int,
        val hedgeStarted: Int,
        val hedgeSecondaryWins: Int,
        val http403: Int,
        val recoverySuccess: Int,
        val recoveryFailure: Int,
    )

    fun consumeLoadingSummary(): LoadingSummary = LoadingSummary(
        spinnerShown = spinnerShown.getAndSet(0),
        spinnerMs = spinnerMs.getAndSet(0),
        spinnerFlickers = spinnerFlickers.getAndSet(0),
        hedgeStarted = hedgeStarted.getAndSet(0),
        hedgeSecondaryWins = hedgeSecondaryWins.getAndSet(0),
        http403 = http403.getAndSet(0),
        recoverySuccess = recoverySuccess.getAndSet(0),
        recoveryFailure = recoveryFailure.getAndSet(0),
    )
}
