package com.vidgrab.app.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.vidgrab.app.core.model.DownloadOption
import com.vidgrab.app.core.model.FormatKind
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

    @Test
    fun `start cap follows measured bandwidth`() {
        assertEquals(720, PlaybackTuning.startCapForBandwidth(0))
        assertEquals(360, PlaybackTuning.startCapForBandwidth(800_000))
        assertEquals(480, PlaybackTuning.startCapForBandwidth(2_000_000))
        assertEquals(720, PlaybackTuning.startCapForBandwidth(10_000_000))
        assertEquals(480, PlaybackTuning.steppedUpHeight(360))
        assertEquals(720, PlaybackTuning.steppedUpHeight(480))
        assertNull(PlaybackTuning.steppedUpHeight(720))
    }

    @Test
    fun `auto choice prefers vp9 then muxed then light frame rate`() {
        fun opt(height: Int, fps: Int, codec: String, muxed: Boolean) = DownloadOption(
            id = "$height-$fps-$codec-$muxed", kind = FormatKind.VIDEO, title = "", info = "",
            ext = "mp4", mimeType = "video/mp4", url = "https://x/$height",
            audioUrl = if (muxed) null else "https://x/a", height = height, fps = fps, codec = codec,
        )
        val options = listOf(
            opt(720, 60, "avc1", muxed = false),
            opt(720, 30, "avc1", muxed = true),
            opt(720, 30, "vp09", muxed = false),
            opt(1080, 30, "vp09", muxed = false),
            opt(480, 30, "avc1", muxed = true),
        )
        // Hardware VP9 wins at the cap height; 1080 is above the cap.
        assertEquals("vp09", PlaybackTuning.chooseAutoOption(options, 720, hardwareVp9 = true)?.codec)
        // Without hardware VP9 the single muxed stream wins.
        assertEquals(null, PlaybackTuning.chooseAutoOption(options, 720, hardwareVp9 = false)?.audioUrl)
        // Lower cap picks the lower height.
        assertEquals(480, PlaybackTuning.chooseAutoOption(options, 480, hardwareVp9 = true)?.height)
    }

    @Test
    fun `step down is judged by rebuffer ratio`() {
        assertEquals(false, PlaybackTuning.shouldStepDown(1_000, 5_000)) // brief blip
        assertEquals(true, PlaybackTuning.shouldStepDown(6_000, 20_000)) // long stall
        assertEquals(false, PlaybackTuning.shouldStepDown(5_000, 120_000)) // rare stall in a long watch
        assertEquals("3to6s", PlaybackTuning.bucketMs(4_500))
    }
}
