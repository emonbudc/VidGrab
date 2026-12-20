package com.vidgrab.app.core.common

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Coarse playback counters shared across modules (UI thumbnail errors, extraction time,
 * player session). Numbers only — never URLs, titles, or anything identifying.
 * The player folds these into one `playback_session` summary per video.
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
}
