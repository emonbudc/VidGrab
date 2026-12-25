package com.vidgrab.app.core.common

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkPriorityTest {
    @Test
    fun noPlaybackKeepsUserLimit() {
        assertEquals(0L, DownloadPriority.effectiveLimitBytesPerSec(0, playbackActive = false))
        assertEquals(100_000L, DownloadPriority.effectiveLimitBytesPerSec(100_000, playbackActive = false))
        assertEquals(0L, DownloadPriority.effectiveLimitBytesPerSec(-5, playbackActive = false))
    }

    @Test
    fun playbackCapsUnlimitedDownloads() {
        assertEquals(
            DownloadPriority.PLAYBACK_CAP_BYTES_PER_SEC,
            DownloadPriority.effectiveLimitBytesPerSec(0, playbackActive = true),
        )
    }

    @Test
    fun playbackNeverRaisesAStricterUserLimit() {
        assertEquals(100_000L, DownloadPriority.effectiveLimitBytesPerSec(100_000, playbackActive = true))
        assertEquals(
            DownloadPriority.PLAYBACK_CAP_BYTES_PER_SEC,
            DownloadPriority.effectiveLimitBytesPerSec(10_000_000, playbackActive = true),
        )
    }
}
