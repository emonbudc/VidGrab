package com.vidgrab.app.core.common

/**
 * Whether a video is playing (or buffering towards playing) right now.
 *
 * Published by the player controller so lower-priority network work — downloads,
 * list prefetch — can yield bandwidth without depending on the media module.
 * A plain volatile flag: readers poll it on their own cadence (the download
 * rate limiter re-reads its limit about once a second).
 */
object PlaybackActivity {
    @Volatile
    var isActive: Boolean = false
}

/**
 * Download-vs-playback priority (Phase 3 speed work): while a video is playing
 * or buffering, downloads are capped so they cannot starve the player's next
 * segments on a thin link. The user's own speed limit always wins when it is
 * stricter; playback ending lifts the cap within the limiter's refresh tick.
 */
object DownloadPriority {
    /** Cap applied to total download throughput while playback is active. */
    const val PLAYBACK_CAP_BYTES_PER_SEC: Long = 512L * 1024

    /**
     * Effective download limit in bytes/sec. [userLimitBytesPerSec] <= 0 means
     * unlimited; the result is 0 (unlimited) only when playback is inactive
     * and the user set no limit.
     */
    fun effectiveLimitBytesPerSec(userLimitBytesPerSec: Long, playbackActive: Boolean): Long {
        if (!playbackActive) return userLimitBytesPerSec.coerceAtLeast(0)
        return if (userLimitBytesPerSec <= 0) {
            PLAYBACK_CAP_BYTES_PER_SEC
        } else {
            minOf(userLimitBytesPerSec, PLAYBACK_CAP_BYTES_PER_SEC)
        }
    }
}
