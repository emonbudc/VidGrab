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
        // Unknown bandwidth starts light for a fast first frame, then steps up.
        assertEquals(480, PlaybackTuning.startCapForBandwidth(0))
        assertEquals(480, PlaybackTuning.startCapForBandwidth(-1))
        assertEquals(360, PlaybackTuning.startCapForBandwidth(800_000))
        assertEquals(480, PlaybackTuning.startCapForBandwidth(2_000_000))
        assertEquals(720, PlaybackTuning.startCapForBandwidth(10_000_000))
        assertEquals(480, PlaybackTuning.steppedUpHeight(360))
        assertEquals(720, PlaybackTuning.steppedUpHeight(480))
        assertNull(PlaybackTuning.steppedUpHeight(720))
    }

    @Test
    fun `auto choice prefers vp9 then muxed then light frame rate`() {
        fun opt(height: Int, fps: Int, codec: String, muxed: Boolean, bitrate: Int = 0) = DownloadOption(
            id = "$height-$fps-$codec-$muxed", kind = FormatKind.VIDEO, title = "", info = "",
            ext = "mp4", mimeType = "video/mp4", url = "https://x/$height",
            audioUrl = if (muxed) null else "https://x/a", height = height, fps = fps, codec = codec,
            bitrate = bitrate,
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
    fun `auto choice ranks hardware av1 first and never picks software av1`() {
        fun opt(height: Int, codec: String, muxed: Boolean = false) = DownloadOption(
            id = "$height-$codec-$muxed", kind = FormatKind.VIDEO, title = "", info = "",
            ext = "mp4", mimeType = "video/mp4", url = "https://x/$height-$codec",
            audioUrl = if (muxed) null else "https://x/a", height = height, fps = 30, codec = codec,
        )
        val options = listOf(
            opt(720, "av01.0.08M.08"),
            opt(720, "vp09.00.40.08"),
            opt(720, "avc1.64001f", muxed = true),
            opt(1080, "av01.0.12M.08"),
        )
        // Hardware AV1 beats hardware VP9 at the cap height.
        assertEquals(
            "av01.0.08M.08",
            PlaybackTuning.chooseAutoOption(options, 720, hardwareVp9 = true, hardwareAv1 = true)?.codec,
        )
        // No hardware AV1: AV1 is excluded entirely, VP9 wins — never software AV1.
        assertEquals(
            "vp09.00.40.08",
            PlaybackTuning.chooseAutoOption(options, 720, hardwareVp9 = true, hardwareAv1 = false)?.codec,
        )
        // AV1-only height above the rest: without hardware AV1 the lower height is chosen.
        assertEquals(
            720,
            PlaybackTuning.chooseAutoOption(options, 1080, hardwareVp9 = true, hardwareAv1 = false)?.height,
        )
        assertEquals(
            1080,
            PlaybackTuning.chooseAutoOption(options, 1080, hardwareVp9 = true, hardwareAv1 = true)?.height,
        )
        // Only AV1 exists and no hardware decoder: no Auto choice (caller falls back).
        assertNull(
            PlaybackTuning.chooseAutoOption(
                listOf(opt(720, "av01.0.08M.08")), 720, hardwareVp9 = true, hardwareAv1 = false,
            ),
        )
    }

    @Test
    fun `muxed wins for fast start only when its bitrate is close`() {
        fun opt(height: Int, codec: String, muxed: Boolean, bitrate: Int) = DownloadOption(
            id = "$height-$codec-$muxed-$bitrate", kind = FormatKind.VIDEO, title = "", info = "",
            ext = "mp4", mimeType = "video/mp4", url = "https://x/$height-$codec",
            audioUrl = if (muxed) null else "https://x/a", height = height, fps = 30, codec = codec,
            bitrate = bitrate,
        )
        // 480p: muxed AVC 900k vs VP9 video 700k (+audio) — close, one connection wins.
        val close = listOf(
            opt(480, "vp09", muxed = false, bitrate = 700),
            opt(480, "avc1", muxed = true, bitrate = 900),
        )
        assertEquals(
            null,
            PlaybackTuning.chooseAutoOption(close, 480, hardwareVp9 = true, hardwareAv1 = true)?.audioUrl,
        )
        // 720p: muxed AVC 2400k vs VP9 1100k — much heavier, lighter separate stream wins.
        val heavy = listOf(
            opt(720, "vp09", muxed = false, bitrate = 1_100),
            opt(720, "avc1", muxed = true, bitrate = 2_400),
        )
        assertEquals(
            "vp09",
            PlaybackTuning.chooseAutoOption(heavy, 720, hardwareVp9 = true, hardwareAv1 = true)?.codec,
        )
        // Unknown bitrates never promote muxed over a hardware codec.
        val unknown = listOf(
            opt(480, "vp09", muxed = false, bitrate = 0),
            opt(480, "avc1", muxed = true, bitrate = 900),
        )
        assertEquals(
            "vp09",
            PlaybackTuning.chooseAutoOption(unknown, 480, hardwareVp9 = true, hardwareAv1 = true)?.codec,
        )
    }

    @Test
    fun `buffer and cache tuning values`() {
        assertEquals(1_200, PlaybackTuning.BUFFER_FOR_PLAYBACK_MS)
        assertEquals(3_500, PlaybackTuning.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
        assertEquals(15_000, PlaybackTuning.minBufferMs(onWifi = true))
        assertEquals(30_000, PlaybackTuning.minBufferMs(onWifi = false))
        // LoadControl invariants: start/rebuffer below min, min below max.
        assertEquals(
            true,
            PlaybackTuning.BUFFER_FOR_PLAYBACK_MS < PlaybackTuning.minBufferMs(onWifi = true) &&
                PlaybackTuning.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS < PlaybackTuning.minBufferMs(onWifi = true) &&
                PlaybackTuning.minBufferMs(onWifi = false) <= PlaybackTuning.MAX_BUFFER_MS,
        )
        assertEquals(512L * 1024 * 1024, PlaybackTuning.CACHE_MAX_BYTES)
    }

    @Test
    fun `step down is judged by rebuffer ratio`() {
        assertEquals(false, PlaybackTuning.shouldStepDown(1_000, 5_000)) // brief blip
        assertEquals(true, PlaybackTuning.shouldStepDown(6_000, 20_000)) // long stall
        assertEquals(false, PlaybackTuning.shouldStepDown(5_000, 120_000)) // rare stall in a long watch
        assertEquals("3to6s", PlaybackTuning.bucketMs(4_500))
    }
}
