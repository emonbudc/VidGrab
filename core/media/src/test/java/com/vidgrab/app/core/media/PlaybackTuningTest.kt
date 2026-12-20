package com.vidgrab.app.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackTuningTest {
    @Test
    fun `googlevideo key ignores expiring signature parameters`() {
        val first = PlaybackTuning.cacheKey(
            "https://rr1---sn.googlevideo.com/videoplayback?expire=111&id=abc.1&itag=136&sig=AAA&ip=1.2.3.4",
        )
        val second = PlaybackTuning.cacheKey(
            "https://rr2---sn.googlevideo.com/videoplayback?expire=222&id=abc.1&itag=136&sig=BBB&ip=5.6.7.8",
        )
        assertEquals(first, second)
    }

    @Test
    fun `different videos and formats get different keys`() {
        val a = PlaybackTuning.cacheKey("https://x.googlevideo.com/videoplayback?id=abc&itag=136")
        val b = PlaybackTuning.cacheKey("https://x.googlevideo.com/videoplayback?id=xyz&itag=136")
        val c = PlaybackTuning.cacheKey("https://x.googlevideo.com/videoplayback?id=abc&itag=140")
        assertEquals(true, a != b && a != c)
    }

    @Test
    fun `non-googlevideo and id-less urls keep the default key`() {
        assertNull(PlaybackTuning.cacheKey("https://cdn.example.com/video.mp4?token=abc"))
        assertNull(PlaybackTuning.cacheKey("https://x.googlevideo.com/videoplayback?itag=136&sig=AAA"))
        assertNull(PlaybackTuning.cacheKey("not a url"))
    }

    @Test
    fun `auto quality steps down to a floor`() {
        assertEquals(480, PlaybackTuning.steppedDownHeight(720))
        assertEquals(360, PlaybackTuning.steppedDownHeight(480))
        assertNull(PlaybackTuning.steppedDownHeight(360))
    }
}
