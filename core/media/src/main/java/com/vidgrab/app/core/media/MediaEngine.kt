package com.vidgrab.app.core.media

import com.vidgrab.app.core.common.FriendlyError

import android.content.Context
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem as ExoMediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.vidgrab.app.core.common.BrowserSession
import com.vidgrab.app.core.common.PlaybackCounters
import com.vidgrab.app.core.common.PlaybackTiming
import com.vidgrab.app.core.model.SubtitleTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** The state the media player reports, mapped to the small set of values the app's player UI needs. */
data class MediaSnapshot(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val ended: Boolean = false,
    val timeMs: Long = 0,
    val lengthMs: Long = 0,
    val bufferingPercent: Int = 0,
    val speed: Float = 1f,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val error: String? = null,
    val hasVideo: Boolean = false,
)

/**
 * The app's single ExoPlayer instance. It plays one media at a time; [PlayerController] owns the queue around it.
 * The video view can be attached and detached as screens come and go; playback (and audio) continues without one.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class MediaEngine private constructor(
    private val context: Context,
    baseClient: OkHttpClient? = null,
) {
    private val _snapshot = MutableStateFlow(MediaSnapshot())
    val snapshot: StateFlow<MediaSnapshot> = _snapshot.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // One shared OkHttp client for playback: connection pooling and HTTP/2 mean the video and
    // audio streams (and the next video) reuse warm connections instead of paying a fresh
    // TCP+TLS handshake on every load, which was a large part of the start-up buffering.
    // Derived from the extractor's client when available: newBuilder shares the connection
    // pool, so connections warmed during extraction serve the first playback segment too.
    private val okHttpClient = (baseClient?.newBuilder() ?: OkHttpClient.Builder())
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Measured link speed; feeds adaptive HLS/DASH and the Auto starting cap. */
    private val bandwidthMeter: DefaultBandwidthMeter by lazy {
        DefaultBandwidthMeter.Builder(context.applicationContext)
            .setResetOnNetworkTypeChange(false)
            .build()
    }

    /** Last measured bitrate (bits/sec), remembered across sessions; 0 = never measured. */
    fun estimatedBitrateBps(): Long {
        val live = runCatching { bandwidthMeter.bitrateEstimate }.getOrDefault(0L)
        if (live > 0) return live
        return context.getSharedPreferences(METRICS_PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_BPS, 0L)
    }

    /** How much media is buffered ahead of the playhead (ms); gates stream-head prefetch. */
    fun bufferedAheadMs(): Long {
        val p = player ?: return 0
        return (p.bufferedPosition - p.currentPosition).coerceAtLeast(0)
    }

    /**
     * Pulls the first [videoBytes] (and [audioBytes] of the separate audio stream) of a
     * likely-next video into the playback disk cache, so autoplay/tap-next/swipe starts
     * from disk instead of waiting for the first segment. Uses the same stable cache key
     * as playback, so the bytes are a hit even though the signed URL will differ.
     * Returns bytes actually downloaded (0 when already cached or cache unavailable).
     * Cancellable: cancelling the calling coroutine cancels the download.
     */
    suspend fun prefetchHead(
        uri: String,
        audioUri: String?,
        headers: Map<String, String>,
        videoBytes: Long,
        audioBytes: Long,
    ): Long {
        val cache = cache() ?: return 0
        var total = 0L
        total += cacheHead(cache, uri, headers, videoBytes)
        if (!audioUri.isNullOrBlank() && audioBytes > 0) {
            total += cacheHead(cache, audioUri, headers, audioBytes)
        }
        return total
    }

    private suspend fun cacheHead(
        cache: SimpleCache,
        uri: String,
        headers: Map<String, String>,
        bytes: Long,
    ): Long {
        if (bytes <= 0 || !(uri.startsWith("http://", true) || uri.startsWith("https://", true))) return 0
        val key = PlaybackTuning.cacheKey(uri) ?: uri
        val already = runCatching { cache.getCachedBytes(key, 0, bytes) }.getOrDefault(0)
        if (already >= bytes * 9 / 10) return 0
        val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: USER_AGENT
        val upstream = if (headers.isEmpty()) baseDataSourceFactory else resolvingFactory(headers, userAgent)
        val dataSource = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .createDataSource()
        val spec = DataSpec.Builder()
            .setUri(Uri.parse(uri))
            .setKey(key)
            .setLength(bytes)
            .build()
        var downloaded = 0L
        val writer = CacheWriter(dataSource, spec, null) { _, bytesCached, _ ->
            downloaded = bytesCached
        }
        return try {
            withContext(Dispatchers.IO) {
                val job = launch { runCatching { writer.cache() } }
                try {
                    job.join()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    writer.cancel()
                    withContext(kotlinx.coroutines.NonCancellable) { job.join() }
                    throw cancelled
                }
            }
            (downloaded - already).coerceAtLeast(0)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.w(TAG, "Stream head prefetch failed", error)
            (downloaded - already).coerceAtLeast(0)
        }
    }

    // Per-session metrics (numbers only, no URL/title): folded into one summary on load/stop/end.
    private var sessionLoadAtMs = 0L
    private var sessionFirstFrameMs = -1L
    private var sessionRebufferCount = 0
    private var sessionRebufferMs = 0L
    private var sessionRebufferSinceMs = 0L
    private var sessionPlayedMs = 0L
    private var sessionCacheBytes = 0L
    private var sessionHeight = 0
    private var seekInFlight = false

    /** Coarse session summary for analytics; set by PlayerController. */
    var onSessionMetrics: ((Map<String, Any?>) -> Unit)? = null

    private fun finishSessionMetrics() {
        if (sessionLoadAtMs == 0L) return
        if (sessionRebufferSinceMs > 0) {
            sessionRebufferMs += SystemClock.elapsedRealtime() - sessionRebufferSinceMs
            sessionRebufferSinceMs = 0
        }
        val extractionMs = PlaybackCounters.consumeExtractionMs()
        val thumbErrors = PlaybackCounters.consumeThumbnailErrors()
        val prefetch = PlaybackCounters.consumePrefetchSummary()
        val loading = PlaybackCounters.consumeLoadingSummary()
        val summary = mapOf<String, Any?>(
            "ttff_bucket" to PlaybackTuning.bucketMs(sessionFirstFrameMs),
            "extraction_bucket" to PlaybackTuning.bucketMs(extractionMs),
            "rebuffer_count" to sessionRebufferCount,
            "rebuffer_bucket" to PlaybackTuning.bucketMs(sessionRebufferMs),
            "played_bucket" to PlaybackTuning.bucketMs(sessionPlayedMs),
            "cache_hit" to (sessionCacheBytes > 0),
            "height" to sessionHeight,
            "thumb_errors" to thumbErrors,
            "switch_gap_bucket" to PlaybackTuning.bucketMs(PlaybackCounters.consumeSwitchGapMs()),
            "prefetch_details_hits" to prefetch.detailsHits,
            "prefetch_head_hits" to prefetch.headHits,
            "prefetch_waste_kb" to (prefetch.wasteBytes / 1024).coerceAtMost(100_000),
            "spinner_shown" to loading.spinnerShown,
            "spinner_bucket" to PlaybackTuning.bucketMs(loading.spinnerMs),
            "spinner_flickers" to loading.spinnerFlickers,
            "hedge_started" to loading.hedgeStarted,
            "hedge_secondary_wins" to loading.hedgeSecondaryWins,
            "http_403" to loading.http403,
            "recovery_success" to loading.recoverySuccess,
            "recovery_failure" to loading.recoveryFailure,
        )
        PlaybackTiming.rebuffer(sessionRebufferCount, sessionRebufferMs)
        Log.i(TAG, "playback_session $summary")
        runCatching { onSessionMetrics?.invoke(summary) }
        // Remember the measured link speed so the next video starts at a sane quality.
        val bps = runCatching { bandwidthMeter.bitrateEstimate }.getOrDefault(0L)
        if (bps > 0) {
            context.getSharedPreferences(METRICS_PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_LAST_BPS, bps).apply()
        }
        sessionLoadAtMs = 0
    }

    private fun beginSessionMetrics() {
        finishSessionMetrics()
        PlaybackTiming.playerLoad()
        sessionLoadAtMs = SystemClock.elapsedRealtime()
        sessionFirstFrameMs = -1
        sessionRebufferCount = 0
        sessionRebufferMs = 0
        sessionRebufferSinceMs = 0
        sessionPlayedMs = 0
        sessionCacheBytes = 0
        sessionHeight = 0
        seekInFlight = false
    }

    /**
     * On-disk playback cache. Rewatching, seeking back, or reopening a video serves bytes from
     * disk instead of the network. Created lazily and kept for the process; if the cache cannot
     * be opened (corrupt/locked) playback falls back to network-only rather than failing.
     */
    @Volatile
    private var playbackCache: SimpleCache? = null
    @Volatile
    private var cacheFailed = false

    private fun cache(): SimpleCache? {
        playbackCache?.let { return it }
        if (cacheFailed) return null
        return synchronized(this) {
            playbackCache ?: runCatching {
                SimpleCache(
                    File(context.cacheDir, "playback-cache"),
                    LeastRecentlyUsedCacheEvictor(PlaybackTuning.CACHE_MAX_BYTES),
                )
            }.onFailure { error ->
                cacheFailed = true
                Log.w(TAG, "Playback cache unavailable, streaming without it", error)
            }.getOrNull()?.also { playbackCache = it }
        }
    }

    private fun httpFactory(userAgent: String): DataSource.Factory =
        OkHttpDataSource.Factory(okHttpClient).setUserAgent(userAgent)

    // The signed-in browser session only applies to Google/YouTube URLs; every other source stays anonymous.
    private val baseDataSourceFactory = resolvingFactory(emptyMap(), USER_AGENT)

    private fun isGoogleVideoCdn(uri: String): Boolean {
        val host = Uri.parse(uri).host?.lowercase() ?: return false
        return host == "googlevideo.com" || host.endsWith(".googlevideo.com")
    }

    private fun resolvingFactory(headers: Map<String, String>, userAgent: String): DataSource.Factory =
        ResolvingDataSource.Factory(DefaultDataSource.Factory(context, httpFactory(userAgent))) { spec ->
            val uriString = spec.uri.toString()
            // Keep signed-in Google session cookies off googlevideo.com CDN media segment requests.
            val merged = if (isGoogleVideoCdn(uriString)) {
                headers
            } else if (headers.isEmpty()) {
                BrowserSession.headers(uriString)
            } else {
                BrowserSession.withSession(uriString, headers)
            }
            if (merged.isEmpty()) spec else spec.withRequestHeaders(merged)
        }

    /** Adds the current video's own headers (yt-dlp's cookies/user agent) on top of the browser session. */
    private fun dataSourceFactory(headers: Map<String, String>, cacheable: Boolean): DataSource.Factory {
        val upstream = if (headers.isEmpty()) {
            baseDataSourceFactory
        } else {
            val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: USER_AGENT
            resolvingFactory(headers, userAgent)
        }
        // Only network media goes through the disk cache; local files and content URIs read direct.
        val cache = if (cacheable) cache() else null
        if (cache == null) return upstream
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setEventListener(object : CacheDataSource.EventListener {
                override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                    sessionCacheBytes += cachedBytesRead
                }
                override fun onCacheIgnored(reason: Int) = Unit
            })
    }

    private var player: ExoPlayer? = null
    private var currentItem: PlayItem? = null
    private val bufferingWatchdog = BufferingWatchdog()

    /** A buffering timeout the player itself never reported; kept until the next load so progress ticks
     *  do not resurrect the spinner over the error. */
    private var latchedError: String? = null
    private var selectedSubtitle: SubtitleTrack? = null
    private var audioOnly = false
    private val views = mutableListOf<PlayerView>()
    private var volume = 1f

    /** The current audio session, for Android's [android.media.audiofx.Equalizer]. */
    @Volatile var audioSessionId: Int = C.AUDIO_SESSION_ID_UNSET
        private set

    val currentTimeMs: Long get() = _snapshot.value.timeMs.coerceAtLeast(0)
    val currentLengthMs: Long get() = _snapshot.value.lengthMs.coerceAtLeast(0)

    /** Some caption files place cues at the left edge (ASS/WebVTT positioning); force every cue to the center. */
    private val centerSubtitlesListener = object : Player.Listener {
        override fun onCues(cueGroup: CueGroup) {
            val centered = cueGroup.cues.map { cue ->
                cue.buildUpon()
                    .setPosition(Cue.DIMEN_UNSET)
                    .setPositionAnchor(Cue.TYPE_UNSET)
                    .setTextAlignment(null)
                    .build()
            }
            views.forEach { it.subtitleView?.setCues(centered) }
        }
    }

    private val listener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            if (sessionLoadAtMs > 0 && sessionFirstFrameMs < 0) {
                sessionFirstFrameMs = SystemClock.elapsedRealtime() - sessionLoadAtMs
            }
            PlaybackCounters.recordFirstFrameAfterSwitch()
            PlaybackTiming.firstFrame(player?.videoSize?.let { minOf(it.width, it.height) } ?: sessionHeight)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            // Rebuffer accounting: stalls after the first frame, excluding seeks the user asked for.
            val now = SystemClock.elapsedRealtime()
            if (playbackState == Player.STATE_BUFFERING && sessionFirstFrameMs >= 0 && !seekInFlight) {
                if (sessionRebufferSinceMs == 0L) {
                    sessionRebufferSinceMs = now
                    sessionRebufferCount++
                }
            } else if (sessionRebufferSinceMs > 0) {
                sessionRebufferMs += now - sessionRebufferSinceMs
                sessionRebufferSinceMs = 0
            }
            if (playbackState == Player.STATE_READY) seekInFlight = false
            if (playbackState == Player.STATE_ENDED) finishSessionMetrics()
            val p = player ?: return
            val cur = _snapshot.value
            _snapshot.value = when (playbackState) {
                Player.STATE_BUFFERING -> cur.copy(
                    isBuffering = true, isPlaying = p.isPlaying, ended = false, error = null,
                    timeMs = p.currentPosition.coerceAtLeast(0),
                )
                Player.STATE_READY -> cur.copy(
                    isBuffering = false, isPlaying = p.isPlaying, ended = false, error = null,
                    timeMs = p.currentPosition.coerceAtLeast(0),
                    lengthMs = duration(p),
                    bufferingPercent = p.bufferedPercentage,
                )
                Player.STATE_ENDED -> cur.copy(
                    isPlaying = false, isBuffering = false, ended = true, bufferingPercent = 100,
                    timeMs = cur.lengthMs.coerceAtLeast(p.currentPosition.coerceAtLeast(0)),
                )
                else -> cur.copy(isPlaying = p.isPlaying)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) PlaybackTiming.playing()
            val p = player ?: return
            _snapshot.value = _snapshot.value.copy(
                isPlaying = isPlaying,
                isBuffering = p.playbackState == Player.STATE_BUFFERING,
                ended = p.playbackState == Player.STATE_ENDED,
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            val httpStatus = httpStatusOf(error)
            Log.e(
                TAG,
                "Playback error code=${error.errorCode} name=${error.errorCodeName}" +
                    (httpStatus?.let { " http=$it" } ?: ""),
                error,
            )
            bufferingWatchdog.reset()
            _snapshot.value = _snapshot.value.copy(
                isPlaying = false, isBuffering = false, ended = false,
                // Never show a raw 403: recovery runs behind this, and if it
                // ultimately fails the user gets a sentence they can act on.
                error = if (httpStatus == 403) {
                    com.vidgrab.app.core.common.PlaybackCounters.recordHttp403()
                    "The site refused this stream. Tap to retry."
                } else {
                    "The video can't be played." + (httpStatus?.let { " (HTTP $it)" } ?: "")
                },
            )
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            sessionHeight = minOf(videoSize.width, videoSize.height)
            val turned = videoSize.unappliedRotationDegrees == 90 || videoSize.unappliedRotationDegrees == 270
            _snapshot.value = _snapshot.value.copy(
                videoWidth = if (turned) videoSize.height else videoSize.width,
                videoHeight = if (turned) videoSize.width else videoSize.height,
                hasVideo = !audioOnly,
            )
        }

        override fun onTracksChanged(tracks: Tracks) {
            val hasVideo = tracks.groups.any { group ->
                group.type == C.TRACK_TYPE_VIDEO && group.isSupported &&
                    (0 until group.length).any { group.isTrackSelected(it) }
            }
            _snapshot.value = _snapshot.value.copy(hasVideo = hasVideo && !audioOnly)
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            this@MediaEngine.audioSessionId = audioSessionId
        }
    }

    init {
        scope.launch {
            while (isActive) {
                delay(500)
                publishProgress()
            }
        }
    }

    fun play(item: PlayItem, startMs: Long, speed: Float, audioOnly: Boolean, subtitle: SubtitleTrack? = null) {
        selectedSubtitle = subtitle
        load(item, startMs, speed, audioOnly)
    }

    private fun load(item: PlayItem, startMs: Long, speed: Float, audioOnly: Boolean) {
        beginSessionMetrics()
        val p = ensurePlayer()
        this.audioOnly = audioOnly
        currentItem = item
        bufferingWatchdog.reset()
        latchedError = null
        _snapshot.value = MediaSnapshot(speed = speed, timeMs = startMs.coerceAtLeast(0))
        val source = runCatching { buildSource(item, selectedSubtitle) }.getOrElse { error ->
            _snapshot.value = MediaSnapshot(error = FriendlyError.message(error, "This video can't be played. Please try again."))
            return
        }
        runCatching {
            p.stop()
            if (startMs > 0) p.setMediaSource(source, startMs) else p.setMediaSource(source)
            p.setPlaybackSpeed(speed)
            p.volume = volume
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, audioOnly)
                .build()
            p.prepare()
            p.playWhenReady = true
        }.onFailure { error ->
            _snapshot.value = MediaSnapshot(error = FriendlyError.message(error, "This video can't be played. Please try again."))
        }
    }

    fun play() {
        // After a buffering timeout the player is paused on a dead stream; prepare it again from here.
        val item = currentItem
        if (latchedError != null && item != null) {
            load(item, currentTimeMs, _snapshot.value.speed, audioOnly)
            return
        }
        player?.play()
    }

    fun pause() {
        player?.pause()
    }

    fun toggle() {
        if (player?.isPlaying == true) pause() else play()
    }

    fun stop() {
        finishSessionMetrics()
        player?.stop()
        player?.clearMediaItems()
        currentItem = null
        bufferingWatchdog.reset()
        latchedError = null
        selectedSubtitle = null
        _snapshot.value = MediaSnapshot()
    }

    fun seekTo(ms: Long) {
        seekInFlight = true
        val p = player ?: return
        val target = ms.coerceAtLeast(0)
        p.seekTo(target)
        _snapshot.value = _snapshot.value.copy(timeMs = target, ended = false)
    }

    fun setSpeed(speed: Float) {
        player?.setPlaybackSpeed(speed)
        _snapshot.value = _snapshot.value.copy(speed = speed)
    }

    fun setVolume(fraction: Float) {
        volume = fraction.coerceIn(0f, 1f)
        player?.volume = volume
    }

    fun setAudioOnly(on: Boolean) {
        audioOnly = on
        val p = player ?: run {
            if (on) _snapshot.value = _snapshot.value.copy(hasVideo = false)
            return
        }
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, on)
            .build()
        if (on) _snapshot.value = _snapshot.value.copy(hasVideo = false)
    }

    /** Caps adaptive video selection at [maxHeight] without stopping or resetting the buffer. */
    fun setMaxVideoHeight(maxHeight: Int) {
        val p = player ?: return
        val height = if (maxHeight > 0) maxHeight else Int.MAX_VALUE
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(Int.MAX_VALUE, height)
            .build()
    }

    /** Attaches a view for the picture; the most recently attached view owns the surface. */
    fun attachVideo(view: PlayerView) {
        val p = ensurePlayer()
        if (views.lastOrNull() === view && view.player === p) return
        views.remove(view)
        views.add(view)
        view.useController = false
        activate(view)
    }

    fun detachVideo(view: PlayerView) {
        val current = views.lastOrNull() === view
        views.remove(view)
        view.player = null
        if (current) views.lastOrNull()?.let(::activate)
    }

    private fun activate(view: PlayerView) {
        view.player = null
        val p = ensurePlayer()
        view.player = p
        // PlayerView adds its cue listener in setPlayer; keep ours last so it can override cue positions.
        p.removeListener(centerSubtitlesListener)
        p.addListener(centerSubtitlesListener)
    }

    fun selectSubtitle(track: SubtitleTrack?): Boolean {
        val item = currentItem ?: return false
        selectedSubtitle = track
        load(item, currentTimeMs, _snapshot.value.speed, audioOnly)
        return true
    }

    fun addSubtitle(uri: Uri, mimeType: String): Boolean =
        selectSubtitle(SubtitleTrack("und", "Selected file", uri.toString(), mimeType))

    fun audioTracks(): List<AudioTrackInfo> {
        val p = player ?: return emptyList()
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        return groups.flatMapIndexed { groupIndex, group ->
            (0 until group.length).mapNotNull { trackIndex ->
                val format = runCatching { group.getTrackFormat(trackIndex) }.getOrNull() ?: return@mapNotNull null
                val label = format.label ?: format.language ?: "Track ${groupIndex + 1}"
                AudioTrackInfo(
                    label = label,
                    id = (groupIndex shl 8) or trackIndex,
                    selected = group.isSelected && runCatching { group.isTrackSelected(trackIndex) }.getOrDefault(false),
                )
            }
        }
    }

    fun selectAudioTrack(id: Int) {
        val p = player ?: return
        val groupIndex = id ushr 8
        val trackIndex = id and 0xff
        val group = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.getOrNull(groupIndex) ?: return
        val override = TrackSelectionOverride(group.mediaTrackGroup, trackIndex)
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(override)
            .build()
    }

    fun release() {
        scope.cancel()
        views.forEach { it.player = null }
        views.clear()
        runCatching { player?.removeListener(listener) }
        runCatching { player?.release() }
        player = null
        currentItem = null
        selectedSubtitle = null
        _snapshot.value = MediaSnapshot()
    }

    /** Wi-Fi/ethernet right now; false on mobile data or when the network state is unreadable. */
    private fun isOnWifi(): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        // Min buffer is network-aware (mobile banks more against dips). LoadControl is fixed
        // for the player's life, so this reflects the network at first play; a network switch
        // mid-session keeps the original target until the player is rebuilt.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                PlaybackTuning.minBufferMs(isOnWifi()),
                PlaybackTuning.MAX_BUFFER_MS,
                PlaybackTuning.BUFFER_FOR_PLAYBACK_MS,
                PlaybackTuning.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(PlaybackTuning.BACK_BUFFER_MS, true)
            .build()
        // Adaptive selection for HLS/DASH: quality follows the measured bandwidth instead of
        // pinning the highest rendition and stalling when the network dips.
        val trackSelector = DefaultTrackSelector(context.applicationContext, AdaptiveTrackSelection.Factory())
        val p = ExoPlayer.Builder(context.applicationContext)
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .setBandwidthMeter(bandwidthMeter)
            .build()
        p.addListener(listener)
        p.volume = volume
        player = p
        return p
    }

    private fun buildSource(item: PlayItem, subtitle: SubtitleTrack?): MediaSource {
        val mainUri = if (audioOnly) item.audioUri?.takeIf { it.isNotBlank() } ?: item.uri else item.uri
        val mainMime = if (audioOnly) null else item.mimeType
        val cacheable = mainUri.startsWith("http://", true) || mainUri.startsWith("https://", true)
        val sourceFactory = dataSourceFactory(item.headers, cacheable)
        val mainItem = mediaItem(mainUri, subtitle, mainMime)
        val separateAudio = if (!audioOnly) item.audioUri?.takeIf { it.isNotBlank() } else null
        if (separateAudio != null && !isAdaptive(mainUri, mainMime) && !isRtsp(mainUri)) {
            return MergingMediaSource(
                progressive(mainItem, sourceFactory),
                progressive(mediaItem(separateAudio, null, null), sourceFactory),
            )
        }
        if (isRtsp(mainUri)) return RtspMediaSource.Factory().createMediaSource(mainItem)
        return DefaultMediaSourceFactory(sourceFactory).createMediaSource(mainItem)
    }

    private fun mediaItem(uriString: String, subtitle: SubtitleTrack?, explicitMime: String? = null): ExoMediaItem {
        val uri = Uri.parse(uriString)
        val builder = ExoMediaItem.Builder().setUri(uri)
        // Signed stream URLs change every extraction; a stable key lets the disk cache hit anyway.
        PlaybackTuning.cacheKey(uriString)?.let(builder::setCustomCacheKey)
        (explicitMime?.takeIf { it.isNotBlank() } ?: inferMime(uri))?.let(builder::setMimeType)
        subtitle?.let { track ->
            val config = ExoMediaItem.SubtitleConfiguration.Builder(Uri.parse(track.url))
                .setMimeType(subtitleMime(track.mimeType))
                .setLanguage(track.language.ifBlank { "und" })
                .setLabel(track.label)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(config))
        }
        return builder.build()
    }

    private fun progressive(item: ExoMediaItem, factory: DataSource.Factory): MediaSource =
        ProgressiveMediaSource.Factory(factory).createMediaSource(item)

    private fun inferMime(uri: Uri): String? {
        val path = uri.path.orEmpty().lowercase()
        return when {
            path.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            else -> null
        }
    }

    private fun isAdaptive(uri: String, mimeType: String? = null): Boolean {
        if (mimeType.equals(MimeTypes.APPLICATION_M3U8, ignoreCase = true) ||
            mimeType.equals(MimeTypes.APPLICATION_MPD, ignoreCase = true)
        ) return true
        val path = Uri.parse(uri).path.orEmpty().lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".mpd")
    }

    private fun isRtsp(uri: String): Boolean = Uri.parse(uri).scheme.equals("rtsp", true)

    private fun subtitleMime(mimeType: String): String = when (mimeType.lowercase()) {
        "text/vtt", "text/webvtt" -> MimeTypes.TEXT_VTT
        "text/x-ssa", "text/x-ass" -> MimeTypes.TEXT_SSA
        "application/ttml+xml", "application/xml", "text/xml" -> MimeTypes.APPLICATION_TTML
        else -> MimeTypes.APPLICATION_SUBRIP
    }

    private fun duration(p: Player): Long =
        p.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0) ?: 0

    private fun publishProgress() {
        val p = player ?: return
        if (p.mediaItemCount == 0 || p.playbackState == Player.STATE_IDLE) return
        val cur = _snapshot.value
        latchedError?.let { error ->
            _snapshot.value = cur.copy(isPlaying = false, isBuffering = false, ended = false, error = error)
            return
        }
        val stalled = bufferingWatchdog.onSample(
            nowMs = SystemClock.elapsedRealtime(),
            buffering = p.playbackState == Player.STATE_BUFFERING,
            playWhenReady = p.playWhenReady,
            isPlaying = p.isPlaying,
            positionMs = p.currentPosition.coerceAtLeast(0),
            bufferedMs = p.bufferedPosition.coerceAtLeast(0),
        )
        if (stalled) {
            // The stream is dead but ExoPlayer keeps retrying underneath; stop the spinner and let the
            // caller recover with a fresh stream instead.
            Log.e(TAG, "Buffering stalled for ${BufferingWatchdog.TIMEOUT_MS}ms with no progress; timing out")
            latchedError = "Loading timed out. Tap to retry."
            p.playWhenReady = false
            _snapshot.value = cur.copy(
                isPlaying = false, isBuffering = false, ended = false,
                timeMs = p.currentPosition.coerceAtLeast(0),
                lengthMs = duration(p),
                error = latchedError,
            )
            return
        }
        if (p.isPlaying) sessionPlayedMs += 500
        _snapshot.value = cur.copy(
            isPlaying = p.isPlaying,
            isBuffering = p.playbackState == Player.STATE_BUFFERING,
            ended = p.playbackState == Player.STATE_ENDED,
            timeMs = p.currentPosition.coerceAtLeast(0),
            lengthMs = duration(p),
            bufferingPercent = p.bufferedPercentage,
            speed = p.playbackParameters.speed,
        )
    }

    private fun httpStatusOf(error: PlaybackException): Int? {
        var cause: Throwable? = error.cause
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
            cause = cause.cause
        }
        return null
    }

    data class AudioTrackInfo(val label: String, val id: Int, val selected: Boolean)

    companion object {
        private const val TAG = "MediaEngine"
        private const val METRICS_PREFS = "playback_metrics"
        private const val KEY_LAST_BPS = "last_bps"
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36"

        /**
         * Hardware AV1 decode, for Auto stream choice: AV1 carries the least bitrate at a
         * height, but only in hardware — software AV1 (the c2.android/omx.google decoders
         * most phones ship) costs battery/heat and drops frames, so it does not count.
         * Same name heuristic as the hardware-VP9 check in DeviceCodecs.
         */
        val hasHardwareAv1: Boolean by lazy {
            runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                    if (info.isEncoder) return@any false
                    val name = info.name.lowercase()
                    val software = name.startsWith("omx.google.") ||
                        name.startsWith("c2.android.") || name.contains(".sw.")
                    !software && info.supportedTypes.any { it.equals("video/av01", ignoreCase = true) }
                }
            }.getOrDefault(false)
        }

        @Volatile
        private var instance: MediaEngine? = null

        fun get(context: Context, baseClient: OkHttpClient? = null): MediaEngine =
            instance ?: synchronized(this) {
                instance ?: MediaEngine(context.applicationContext, baseClient).also { instance = it }
            }
    }
}
