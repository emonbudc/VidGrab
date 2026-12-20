package com.vidgrab.app.core.common

/** Desktop counterpart of the Android codec probe: ffmpeg/VLC handle AV1, so every ladder step is offered. */
object DeviceCodecs {
    val canDecodeAv1: Boolean = true
    val hasHardwareVp9: Boolean = true
}
