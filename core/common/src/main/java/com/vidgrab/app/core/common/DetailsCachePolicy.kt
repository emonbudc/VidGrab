package com.vidgrab.app.core.common

/**
 * Freshness rules for the on-disk details cache (Phase 1 speed work).
 *
 * Signed stream URLs (googlevideo) carry an `expire=<epoch-seconds>` parameter;
 * a cached entry is only served while every signed URL it holds is still valid
 * with a safety margin, so a replay after an app restart starts instantly
 * instead of re-extracting — and never starts on a URL about to be refused.
 * Entries without any signed expiry fall back to the short memory-cache TTL.
 * A 403 at playback still invalidates the entry and re-extracts (recovery path).
 */
object DetailsCachePolicy {
    /** Hard cap regardless of signed expiry: metadata/related go stale too. */
    const val DISK_MAX_AGE_MS = 6 * 60 * 60 * 1000L

    /** TTL when no signed expiry can be read from the stream URLs. */
    const val UNSIGNED_TTL_MS = 30 * 60 * 1000L

    /** Refuse to serve a signed URL this close to its expiry. */
    const val EXPIRY_MARGIN_MS = 120_000L

    private val expireParam = Regex("[?&]expire=(\\d{9,})")

    /** Earliest signed expiry (epoch ms) across [urls], or null when none carry one. */
    fun earliestExpiryMs(urls: List<String?>): Long? =
        urls.asSequence()
            .filterNotNull()
            .mapNotNull { expireParam.find(it)?.groupValues?.get(1)?.toLongOrNull() }
            .minOrNull()
            ?.times(1000)

    /** True when an entry stored at [storedAtMs] may still be served at [nowMs]. */
    fun isFresh(storedAtMs: Long, urls: List<String?>, nowMs: Long): Boolean {
        val age = nowMs - storedAtMs
        if (age < 0 || age >= DISK_MAX_AGE_MS) return false
        val expiry = earliestExpiryMs(urls) ?: return age < UNSIGNED_TTL_MS
        return expiry - nowMs > EXPIRY_MARGIN_MS
    }
}
