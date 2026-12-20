package com.vidgrab.app.core.common

import android.media.MediaCodecList

/** What this phone can play, so downloads never offer a format the user couldn't watch. */
object DeviceCodecs {
    /** AV1 (Facebook's and YouTube's HD ladders): hardware on newer phones, software on most Android 10+. */
    val canDecodeAv1: Boolean by lazy { hasDecoder("video/av01") }

    /**
     * Hardware VP9 decode. VP9 streams carry ~25–35% less bitrate than AVC at the same
     * height, so Auto prefers them when the phone decodes in hardware; software VP9 would
     * trade buffering for battery/heat, so it does not count.
     */
    val hasHardwareVp9: Boolean by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals("video/x-vnd.on2.vp9", ignoreCase = true) } &&
                    !isSoftwareCodec(info.name)
            }
        }.getOrDefault(false)
    }

    private fun isSoftwareCodec(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains(".sw.")
    }

    private fun hasDecoder(mime: String): Boolean = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
    }.getOrDefault(false)
}
