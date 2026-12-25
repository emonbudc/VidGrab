package com.vidgrab.app.prefetch

import com.vidgrab.app.core.common.DeviceCodecs
import com.vidgrab.app.core.data.MediaRepository
import com.vidgrab.app.core.data.StreamHeadPrefetcher
import com.vidgrab.app.core.media.PlaybackTuning
import com.vidgrab.app.core.media.PlayerController
import kotlinx.coroutines.CancellationException

/**
 * [StreamHeadPrefetcher] backed by the player: picks the same Auto stream a tap
 * would start with (bandwidth cap + hardware VP9 preference) and pulls its head
 * into the playback cache under the stable cache key, so the bytes are a hit
 * even though the signed URL will differ by tap time. Details come from the
 * repository cache the list prefetch just warmed, so this adds no extraction.
 */
class AppStreamHeadPrefetcher(
    private val media: MediaRepository,
    private val player: PlayerController,
) : StreamHeadPrefetcher {
    override suspend fun prefetchHead(url: String, videoBytes: Long, audioBytes: Long): Long {
        val details = try {
            media.details(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return 0
        }
        val cap = PlaybackTuning.startCapForBandwidth(player.estimatedBitrateBps())
        val option = PlaybackTuning.chooseAutoOption(
            details.options, cap, DeviceCodecs.hasHardwareVp9,
        )
        val uri = option?.url ?: details.playbackUrl ?: return 0
        return try {
            player.prefetchHead(uri, option?.audioUrl, details.headers, videoBytes, audioBytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            0
        }
    }
}
