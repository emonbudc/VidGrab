package com.vidgrab.app.core.media

/**
 * Detects a stream that buffers forever: buffering with play requested, but neither the playhead nor the
 * buffered position advances. Slow networks still make progress, so they never trip this; a dead or
 * rejected stream (expired URL, HTTP 403, stalled merge) does, and the player can surface an error
 * instead of spinning without end.
 */
internal class BufferingWatchdog(private val timeoutMs: Long = TIMEOUT_MS) {
    private var stalledSinceMs: Long? = null
    private var lastPositionMs = 0L
    private var lastBufferedMs = 0L

    fun reset() {
        stalledSinceMs = null
    }

    /** Returns true once buffering has made no progress for [timeoutMs]. */
    fun onSample(
        nowMs: Long,
        buffering: Boolean,
        playWhenReady: Boolean,
        isPlaying: Boolean,
        positionMs: Long,
        bufferedMs: Long,
    ): Boolean {
        if (!buffering || !playWhenReady || isPlaying) {
            reset()
            return false
        }
        val progressed = positionMs > lastPositionMs + PROGRESS_EPSILON_MS ||
            bufferedMs > lastBufferedMs + PROGRESS_EPSILON_MS
        if (stalledSinceMs == null || progressed) {
            stalledSinceMs = nowMs
            lastPositionMs = positionMs
            lastBufferedMs = bufferedMs
            return false
        }
        return nowMs - (stalledSinceMs ?: nowMs) >= timeoutMs
    }

    companion object {
        const val TIMEOUT_MS = 20_000L
        private const val PROGRESS_EPSILON_MS = 1_000L
    }
}
