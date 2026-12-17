package com.vidgrab.app.core.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferingWatchdogTest {
    private fun sample(
        watchdog: BufferingWatchdog,
        nowMs: Long,
        buffering: Boolean = true,
        playWhenReady: Boolean = true,
        isPlaying: Boolean = false,
        positionMs: Long = 0,
        bufferedMs: Long = 0,
    ) = watchdog.onSample(nowMs, buffering, playWhenReady, isPlaying, positionMs, bufferedMs)

    @Test
    fun `stalled buffering times out`() {
        val watchdog = BufferingWatchdog(timeoutMs = 20_000)
        assertFalse(sample(watchdog, nowMs = 0))
        assertFalse(sample(watchdog, nowMs = 19_999))
        assertTrue(sample(watchdog, nowMs = 20_000))
    }

    @Test
    fun `buffered progress keeps resetting the clock`() {
        val watchdog = BufferingWatchdog(timeoutMs = 20_000)
        assertFalse(sample(watchdog, nowMs = 0, bufferedMs = 0))
        assertFalse(sample(watchdog, nowMs = 15_000, bufferedMs = 5_000))
        assertFalse(sample(watchdog, nowMs = 34_999, bufferedMs = 5_000))
        assertTrue(sample(watchdog, nowMs = 35_000, bufferedMs = 5_000))
    }

    @Test
    fun `playing or paused buffering never times out`() {
        val watchdog = BufferingWatchdog(timeoutMs = 20_000)
        assertFalse(sample(watchdog, nowMs = 0))
        assertFalse(sample(watchdog, nowMs = 60_000, isPlaying = true))
        assertFalse(sample(watchdog, nowMs = 61_000))
        assertFalse(sample(watchdog, nowMs = 120_000, playWhenReady = false))
        assertFalse(sample(watchdog, nowMs = 121_000, buffering = false))
    }
}
