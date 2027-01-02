package com.vidgrab.app.feature.video

import com.vidgrab.app.core.common.FriendlyError

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vidgrab.app.core.common.BrowserSession
import com.vidgrab.app.core.common.LoadState
import com.vidgrab.app.core.common.loadCatching
import com.vidgrab.app.core.data.SavedVideosRepository
import com.vidgrab.app.core.model.SavedVideo
import com.vidgrab.app.core.data.MediaRepository
import com.vidgrab.app.core.media.PlayItem
import com.vidgrab.app.core.media.PlaybackTuning
import com.vidgrab.app.core.media.PlayerController
import com.vidgrab.app.core.model.ChannelDetails
import com.vidgrab.app.core.model.FormatKind
import com.vidgrab.app.core.model.ItemKind
import com.vidgrab.app.core.model.MediaItem
import com.vidgrab.app.core.model.PlaylistDetails
import com.vidgrab.app.core.model.VideoDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val AUTO = "Auto"

class VideoViewModel(
    private val media: MediaRepository,
    val player: PlayerController,
    private val savedVideos: SavedVideosRepository,
) : ViewModel() {
    private val _details = MutableStateFlow<LoadState<VideoDetails>>(LoadState.Loading)
    val details: StateFlow<LoadState<VideoDetails>> = _details

    /** Related videos beyond the first page, appended as the user scrolls (unlimited). */
    data class RelatedMore(
        val items: List<MediaItem> = emptyList(),
        val loading: Boolean = false,
        val hasMore: Boolean = true,
    )

    private val _relatedMore = MutableStateFlow(RelatedMore())
    val relatedMore: StateFlow<RelatedMore> = _relatedMore
    private var relatedCursor: Any? = null
    private var relatedMoreJob: Job? = null
    private var url: String? = null
    private val pageUrl = MutableStateFlow<String?>(null)

    /** Automatic recovery from a dead stream: 1 = fresh extraction, 2 = muxed/HLS fallback, then give up. */
    private var recoveryAttempt = 0
    private var recovering = false
    /** True while a dead stream (e.g. HTTP 403) is being recovered behind the scenes. */
    private val _recovering = MutableStateFlow(false)
    val recoveringFlow: StateFlow<Boolean> = _recovering
    private var recoveryCounted = false

    /**
     * Auto quality ceiling. Starts at 720p; if playback keeps stalling mid-video the ceiling
     * steps down (720 → 480 → 360) and playback resumes at the same position on the lighter
     * stream, instead of buffering at a bitrate the network cannot sustain.
     */
    // 480 until bandwidth is measured / earned by a clean watch (see startCapForBandwidth).
    private var autoCap = 480
    private var wasBuffering = false
    private var hasPlayed = false
    private var lastStepDownAtMs = 0L
    private var rebufferMs = 0L
    private var rebufferSinceMs = 0L
    private var playedMs = 0L
    private var lastTickMs = 0L
    private var lastPositionMs = 0L
    private var seekGraceUntilMs = 0L
    private var steppedDownThisVideo = false

    /** The in-flight details load; a newer tap cancels the older one so it can never play over it. */
    private var loadJob: Job? = null
    private var relatedJob: Job? = null
    private var prefetchJob: Job? = null
    /** URLs already prefetched from this page, so the account list doesn't redo the same up-next. */
    private val prefetchedUrls = mutableSetOf<String>()
    /** Pending prefetch candidates (url to current-page item url), drained in order by one worker. */
    private val prefetchQueue = ArrayDeque<Pair<String, String?>>()
    /** Whether this video is in Watch later. One flow for the screen's lifetime, following the loaded URL. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val savedFlow: StateFlow<Boolean> = pageUrl.flatMapLatest { u -> if (u == null) flowOf(false) else savedVideos.isSaved(u) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        viewModelScope.launch {
            player.state.collect { state ->
                trackBufferingForAutoQuality(state)
                if (state.isPlaying) {
                    if (recoveryAttempt > 0 && !recoveryCounted) {
                        com.vidgrab.app.core.common.PlaybackCounters.recordRecovery(true)
                        recoveryCounted = true
                    }
                    recoveryAttempt = 0
                    recovering = false
                    _recovering.value = false
                } else if (state.error == null) {
                    recovering = false
                    _recovering.value = false
                } else {
                    recoverFromError()
                }
            }
        }
        viewModelScope.launch {
            BrowserSession.generation.drop(1).collect {
                if (url == null) return@collect
                val state = _details.value
                val loaded = (state as? LoadState.Success)?.data
                val playingThis = loaded != null && player.state.value.current?.id == "web:" + loaded.item.url
                val idle = player.state.value.current == null
                val missing = state is LoadState.Error || loaded == null || !loaded.hasPlayableStream()
                if (missing && (playingThis || idle)) {
                    reload(force = true, resumeAt = player.currentPositionMs.takeIf { it > 0 })
                }
            }
        }
    }

    private fun VideoDetails.hasPlayableStream(): Boolean =
        playbackUrl != null || hlsUrl != null || dashUrl != null || audioPlaybackUrl != null ||
            options.any { it.url.isNotBlank() }

    fun load(url: String, force: Boolean = false) {
        val current = _details.value
        val loaded = (current as? LoadState.Success)?.data
        if (this.url == url && !force && current !is LoadState.Error &&
            (loaded == null || loaded.hasPlayableStream())
        ) return
        if (this.url != url) {
            recoveryAttempt = 0
            recovering = false
            _recovering.value = false
            recoveryCounted = false
            // Start at what the measured link can carry; a clean previous video earns one rung up.
            val measured = PlaybackTuning.startCapForBandwidth(player.estimatedBitrateBps())
            autoCap = if (!steppedDownThisVideo && playedMs > 60_000) {
                PlaybackTuning.steppedUpHeight(autoCap) ?: autoCap
            } else {
                measured
            }
            wasBuffering = false
            hasPlayed = false
            rebufferMs = 0
            rebufferSinceMs = 0
            playedMs = 0
            steppedDownThisVideo = false
            // Opening a different video stops the old one's sound at once; extraction of the
            // new one takes seconds and the old audio must not play over the loading page.
            // The same video (mini-player return) keeps playing untouched.
            val currentId = player.state.value.current?.id
            val sameVideo = currentId != null &&
                com.vidgrab.app.core.common.Urls.youtubeVideoId(currentId) != null &&
                com.vidgrab.app.core.common.Urls.youtubeVideoId(currentId) ==
                com.vidgrab.app.core.common.Urls.youtubeVideoId(url)
            if (currentId != null && !sameVideo) player.pause()
            // A switch starts now (tap/autoplay/next); first frame of the new video ends the gap.
            com.vidgrab.app.core.common.PlaybackCounters.markSwitchStart()
            com.vidgrab.app.core.common.PlaybackTiming.begin(if (media.isOnWifi()) "wifi" else "mobile")
            prefetchJob?.cancel()
            prefetchQueue.clear()
            prefetchedUrls.clear()
            relatedJob?.cancel()
            relatedMoreJob?.cancel()
            relatedCursor = null
            _relatedMore.value = RelatedMore()
        }
        this.url = url
        reload(force, resumeAt = null)
    }

    private fun reload(force: Boolean, resumeAt: Long?, keepCurrent: Boolean = false) {
        val target = url ?: return
        // Recovery keeps the page (and Up next) on screen; only the stream is replaced.
        val previous = (_details.value as? LoadState.Success)?.data
        if (!keepCurrent || previous == null) _details.value = LoadState.Loading
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val startedAt = System.currentTimeMillis()
            val r = loadCatching { media.details(target, force, hedge = true) }
            // A newer tap superseded this load while it was extracting: never play over it.
            if (url != target) return@launch
            val extractionMs = System.currentTimeMillis() - startedAt
            com.vidgrab.app.core.common.PlaybackCounters.recordExtraction(extractionMs)
            com.vidgrab.app.core.common.PlaybackTiming.extractionDone(
                com.vidgrab.app.core.common.PlaybackTiming.lastPath, extractionMs,
            )
            if (r is LoadState.Error && keepCurrent && previous != null) {
                // Fresh extraction failed too: keep the page, try the muxed fallback.
                _details.value = LoadState.Success(previous)
                recovering = false
                recoverFromError()
                return@launch
            }
            if (r is LoadState.Success) {
                // Playable-first: the stream URL is in hand, so the player
                // loads before the page state (related list, quality menu,
                // subtitles) is published and composed. NewPipe's StreamInfo
                // is one monolithic call, so extraction itself cannot hand
                // over a URL earlier; everything after it must not queue
                // ahead of the first segment. Related/prefetch follow behind
                // the healthy-buffer gate below.
                val playing = player.state.value.current?.id == "web:" + r.data.item.url
                if (resumeAt != null && playing) {
                    play(r.data, audioOnly = player.state.value.audioOnly, at = resumeAt)
                } else if (force || !playing) {
                    // Coming back from the mini player: this video is already playing (maybe in listen mode); keep it going.
                    play(r.data, audioOnly = false)
                }
                _details.value = r
                // The video's own URL, not the link it was opened from (youtu.be/…?si=…), so it matches what was saved.
                pageUrl.value = r.data.item.url
                loadRelated(target)
                prefetchRelated(r.data)
                // No related at all (e.g. yt-dlp won the hedge): seed expansion
                // from this video itself fills Up next instead of leaving it
                // empty — gated like the rest, it is extraction work too.
                if (r.data.related.isEmpty()) loadMoreRelated(gated = true)
            } else {
                _details.value = r
            }
        }
    }

    /**
     * Prefetch, in priority order, but only behind a healthy buffer (Phase 1):
     * up-next extraction used to start the moment the current video loaded and
     * share its first segments' network. Now nothing prefetches until playback
     * is running with >=5s buffered ahead (or the whole short video is in).
     * Candidates queue into one worker, so the account-related merge appending
     * more candidates can no longer cancel the up-next chain mid-gate.
     * Leaving the page or opening another video cancels the whole chain.
     */
    private fun prefetchRelated(d: VideoDetails) = prefetchUrls(d.related, d.item.url)

    private fun prefetchUrls(related: List<MediaItem>, currentUrl: String? = null) {
        val mode = player.prefs.prefetchMode
        if (mode == com.vidgrab.app.core.model.PrefetchMode.OFF) return
        val candidates = related.filter { it.kind == ItemKind.VIDEO && !it.isLive }
            .map { it.url }
            .filter { prefetchedUrls.add(it) }
            .take(3)
        if (candidates.isEmpty()) return
        candidates.forEach { prefetchQueue.addLast(it to currentUrl) }
        if (prefetchJob?.isActive == true) return
        prefetchJob = viewModelScope.launch {
            var firstInDrain = true
            while (prefetchQueue.isNotEmpty()) {
                val (next, current) = prefetchQueue.removeFirst()
                if (!waitForHealthyBuffer(current, minAheadMs = 5_000, timeoutMs = 45_000)) {
                    // Page moved on or buffer never got healthy: drop the
                    // rest too, and let a future page schedule them again.
                    prefetchedUrls.remove(next)
                    while (prefetchQueue.isNotEmpty()) {
                        prefetchedUrls.remove(prefetchQueue.removeFirst().first)
                    }
                    break
                }
                media.prefetchDetails(listOf(next), mode)
                // Stream head only on Wi-Fi (even in all-networks mode details may use mobile,
                // head bytes may not), for the up-next only, behind a deeper buffer.
                if (firstInDrain && media.isOnWifi() &&
                    waitForHealthyBuffer(current, minAheadMs = 10_000, timeoutMs = 45_000)
                ) {
                    prefetchStreamHead(next)
                }
                firstInDrain = false
            }
        }
    }

    /**
     * Waits until playback has [minAheadMs] buffered ahead (first frame is
     * long past by then); false when the page moved on. On timeout returns
     * [proceedOnTimeout]: prefetch gives up, the related list still loads
     * (it is page content, not speculation) once first segments had their
     * chance — or at once when playback ended/errored and competes no more.
     */
    private suspend fun waitForHealthyBuffer(
        currentUrl: String?,
        minAheadMs: Long = 10_000,
        timeoutMs: Long = 45_000,
        proceedOnTimeout: Boolean = false,
    ): Boolean {
        var waited = 0L
        while (waited < timeoutMs) {
            val state = player.state.value
            if (currentUrl != null && state.current?.id != "web:" + currentUrl) return false
            if (state.error != null || state.ended) return proceedOnTimeout
            val ahead = player.bufferedAheadMs()
            val remaining = if (state.durationMs > 0) state.durationMs - state.positionMs else Long.MAX_VALUE
            if (!state.isBuffering && (ahead >= minAheadMs || ahead >= remaining - 1_000)) return true
            delay(500)
            waited += 500
        }
        return proceedOnTimeout
    }

    /** Downloads the head of the up-next Auto stream into the playback cache. */
    private suspend fun prefetchStreamHead(url: String) {
        val details = runCatching { media.details(url) }.getOrNull() ?: return
        val cap = PlaybackTuning.startCapForBandwidth(player.estimatedBitrateBps())
        val option = PlaybackTuning.chooseAutoOption(
            details.options, cap, com.vidgrab.app.core.common.DeviceCodecs.hasHardwareVp9, com.vidgrab.app.core.media.MediaEngine.hasHardwareAv1,
        )
        val uri = option?.url ?: details.playbackUrl ?: return
        val bytes = runCatching {
            player.prefetchHead(uri, option?.audioUrl, details.headers, HEAD_VIDEO_BYTES, HEAD_AUDIO_BYTES)
        }.getOrDefault(0)
        media.recordHeadPrefetch(url, bytes)
    }

    /** Replaces the anonymous related list once the signed-in account's recommendations arrive. */
    private fun loadRelated(target: String) {
        relatedJob?.cancel()
        relatedJob = viewModelScope.launch {
            // Healthy-buffer gate (was a flat 1.5s): the account related
            // fetch waits until playback has 5s buffered, so it never shares
            // the first segments' network; 20s cap so the list still arrives
            // on a slow link. It merges in below without moving the screen.
            val itemUrl = (_details.value as? LoadState.Success)?.data?.item?.url
            if (!waitForHealthyBuffer(itemUrl, minAheadMs = 5_000, timeoutMs = 20_000, proceedOnTimeout = true)) {
                return@launch
            }
            if (url != target) return@launch
            val page = try {
                media.relatedPage(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (url != target) return@launch
            val data = (_details.value as? LoadState.Success)?.data ?: return@launch
            val related = page?.items.orEmpty()
            if (related.isEmpty()) {
                // Signed out or continuation failed: seed expansion fills Up next.
                if (data.related.isEmpty() && _relatedMore.value.items.isEmpty()) loadMoreRelated(gated = true)
                return@launch
            }
            relatedCursor = page?.nextPage
            // Merge, never replace: cards already on screen (and the up-next
            // being prefetched) stay put; account picks append below them.
            val known = data.related.mapTo(mutableSetOf()) { it.url }
            val merged = data.related + related.filter { known.add(it.url) }
            _details.value = LoadState.Success(data.copy(related = merged))
            prefetchUrls(merged, data.item.url)
        }
    }

    /**
     * Appends the next related page; called as the list nears its end. Never
     * just ends. [gated] is for the automatic first fill (seed expansion is
     * extraction work and waits for a healthy buffer); a scroll-triggered
     * call is the user asking, so it runs at once.
     */
    fun loadMoreRelated(gated: Boolean = false) {
        val target = url ?: return
        val state = _relatedMore.value
        if (state.loading || !state.hasMore) return
        val data = (_details.value as? LoadState.Success)?.data ?: return
        _relatedMore.update { it.copy(loading = true) }
        relatedMoreJob = viewModelScope.launch {
            if (gated) {
                val itemUrl = (_details.value as? LoadState.Success)?.data?.item?.url
                if (!waitForHealthyBuffer(itemUrl, minAheadMs = 5_000, timeoutMs = 20_000, proceedOnTimeout = true)) {
                    _relatedMore.update { it.copy(loading = false) }
                    return@launch
                }
                if (url != target) {
                    _relatedMore.update { it.copy(loading = false) }
                    return@launch
                }
            }
            // Keep pulling until fresh items land: a duplicate-only page used
            // to end the scroll because the near-end trigger never re-fired.
            var fresh: List<MediaItem> = emptyList()
            var hasMore = true
            var rounds = 0
            while (fresh.isEmpty() && hasMore && rounds++ < 6) {
                val current = (_details.value as? LoadState.Success)?.data ?: break
                val seeds = (listOf(target) + current.related.map { it.url } +
                    _relatedMore.value.items.map { it.url }).distinct()
                val page = try {
                    media.relatedMore(target, relatedCursor, seeds)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
                if (url != target) return@launch
                if (page == null) break
                relatedCursor = page.nextPage
                hasMore = page.nextPage != null
                val known = seeds.toSet()
                fresh = page.items.filter { it.url !in known }
            }
            if (url != target) return@launch
            _relatedMore.update {
                it.copy(
                    items = (it.items + fresh).distinctBy { i -> i.url },
                    loading = false,
                    hasMore = hasMore,
                )
            }
        }
    }

    fun retry() {
        recoveryAttempt = 0
        recovering = false
        _recovering.value = false
        recoveryCounted = false
        url?.let { media.invalidateDetails(it) }
        url?.let { load(it, force = true) }
    }

    /**
     * A stream that errors or stalls (expired URL, HTTP 403, dead merge) recovers on its own: first a
     * fresh extraction bypassing the details cache, then the muxed/HLS stream, both from the same
     * position. After that the error stays for the manual retry button.
     */
    private fun recoverFromError() {
        val loaded = (_details.value as? LoadState.Success)?.data ?: return
        val state = player.state.value
        if (state.current?.id != "web:" + loaded.item.url) return
        if (recovering) return
        if (recoveryAttempt >= 2) {
            if (!recoveryCounted) {
                com.vidgrab.app.core.common.PlaybackCounters.recordRecovery(false)
                recoveryCounted = true
            }
            _recovering.value = false
            return
        }
        recovering = true
        _recovering.value = true
        recoveryAttempt++
        val at = player.currentPositionMs
        if (recoveryAttempt == 1) {
            // HTTP 403 = the cached stream link was refused (expired/IP-bound/
            // bot check): drop it and re-extract through the hedged paths
            // behind the scenes — the user never sees the raw refusal.
            val refused = state.error?.contains("403") == true ||
                state.error?.contains("refused this stream") == true
            if (refused) url?.let { media.invalidateDetails(it) }
            reload(force = true, resumeAt = at, keepCurrent = true)
        } else if (!playFallback(loaded, at)) {
            recovering = false
            _recovering.value = false
        }
    }

    /**
     * Counts mid-playback buffering episodes in Auto mode. The initial load does not count;
     * after [PlaybackTuning.BUFFERING_EPISODES_BEFORE_STEP_DOWN] stalls the Auto ceiling drops
     * one rung and the lighter stream resumes from the same position. A cooldown keeps one bad
     * patch of network from dropping quality twice in a row.
     */
    private fun trackBufferingForAutoQuality(state: com.vidgrab.app.core.media.PlaybackState) {
        val loaded = (_details.value as? LoadState.Success)?.data ?: return
        if (state.current?.id != "web:" + loaded.item.url || state.audioOnly) return
        val now = System.currentTimeMillis()
        if (lastTickMs > 0 && state.isPlaying) playedMs += (now - lastTickMs).coerceIn(0, 2_000)
        lastTickMs = now
        // A position jump means the user seeked; the buffering after it is not the network's fault.
        if (kotlin.math.abs(state.positionMs - lastPositionMs) > 3_000 && hasPlayed) {
            seekGraceUntilMs = now + 5_000
        }
        lastPositionMs = state.positionMs
        if (state.isPlaying) hasPlayed = true
        val bufferingNow = state.isBuffering && state.error == null && hasPlayed && now > seekGraceUntilMs
        if (bufferingNow && !wasBuffering) {
            rebufferSinceMs = now
        } else if (!bufferingNow && wasBuffering && rebufferSinceMs > 0) {
            rebufferMs += now - rebufferSinceMs
            rebufferSinceMs = 0
            val nextCap = PlaybackTuning.steppedDownHeight(autoCap)
            if (_quality.value == AUTO && nextCap != null &&
                PlaybackTuning.shouldStepDown(rebufferMs, playedMs) &&
                now - lastStepDownAtMs > 30_000
            ) {
                autoCap = nextCap
                steppedDownThisVideo = true
                rebufferMs = 0
                playedMs = 0
                hasPlayed = false
                lastStepDownAtMs = now
                if (state.current?.mimeType != null) {
                    // Adaptive stream: cap track selector in place without wiping the buffer.
                    player.setMaxVideoHeight(nextCap)
                } else {
                    val speed = state.speed
                    play(loaded, audioOnly = false, at = player.currentPositionMs)
                    player.setSpeed(speed)
                }
            }
        }
        wasBuffering = bufferingNow
    }

    /** Plays the single-file muxed (or HLS/DASH) stream instead of the merged video+audio pair. */
    private fun playFallback(d: VideoDetails, at: Long): Boolean {
        val audioOnly = player.state.value.audioOnly
        val uri = if (audioOnly) d.audioPlaybackUrl ?: d.playbackUrl
        else d.playbackUrl ?: d.hlsUrl ?: d.dashUrl
        uri ?: return false
        val current = player.state.value.current
        if (current?.uri == uri && current.audioUri == null) return false
        val item = d.item
        player.play(
            listOf(PlayItem(id = "web:" + item.url, uri = uri, title = item.title, artist = item.uploader, artwork = item.thumbnail, isVideo = !audioOnly,
                startPositionMs = at, subtitles = d.subtitles, headers = d.headers)),
            audioOnly = audioOnly,
        )
        return true
    }

    /** "Auto" or a height like "720p"; the player's Quality menu. */
    private val _quality = MutableStateFlow(AUTO)
    val quality: StateFlow<String> = _quality

    /** Heights the player can switch to (video streams with sound, or with a separate audio stream), best first. */
    fun qualities(): List<String> {
        val d = (details.value as? LoadState.Success)?.data ?: return emptyList()
        return d.options.filter { it.kind == FormatKind.VIDEO && it.height > 0 && it.protocol == com.vidgrab.app.core.model.StreamProtocol.HTTP }
            .map { it.height }.distinct().sortedDescending().map { "${it}p" }
    }

    /** Switches the stream and carries on from the same moment. */
    fun setQuality(label: String) {
        val d = (details.value as? LoadState.Success)?.data ?: return
        _quality.value = label
        val speed = player.state.value.speed
        play(d, audioOnly = false, at = player.currentPositionMs)
        player.setSpeed(speed)
    }

    private fun play(d: VideoDetails, audioOnly: Boolean, at: Long = 0) {
        val item = d.item
        val hardwareVp9 = com.vidgrab.app.core.common.DeviceCodecs.hasHardwareVp9
        val chosen = _quality.value.removeSuffix("p").toIntOrNull()?.let { h ->
            PlaybackTuning.chooseAutoOption(d.options, h, hardwareVp9, com.vidgrab.app.core.media.MediaEngine.hasHardwareAv1)
                ?.takeIf { it.height == h }
        }
        // Auto: lightest stream at the highest height the cap allows (VP9/muxed/low-fps
        // first — see PlaybackTuning.chooseAutoOption); above-cap only when nothing fits.
        val hd = chosen
            ?: PlaybackTuning.chooseAutoOption(d.options, autoCap, hardwareVp9, com.vidgrab.app.core.media.MediaEngine.hasHardwareAv1)
            ?: if (autoCap >= 720) {
                PlaybackTuning.chooseAutoOption(d.options, Int.MAX_VALUE, hardwareVp9, com.vidgrab.app.core.media.MediaEngine.hasHardwareAv1)
            } else {
                null
            }
        val isAuto = _quality.value == AUTO
        val hls = d.hlsUrl?.takeIf { it.isNotBlank() }
        val dash = d.dashUrl?.takeIf { it.isNotBlank() }
        val (uri, audio, mime) = when {
            audioOnly && d.audioPlaybackUrl != null -> Triple(d.audioPlaybackUrl, null, null)
            item.isLive && hls != null -> Triple(hls, null, "application/x-mpegURL")
            !audioOnly && isAuto && hls != null -> Triple(hls, null, "application/x-mpegURL")
            !audioOnly && isAuto && dash != null -> Triple(dash, null, "application/dash+xml")
            hd != null -> Triple(hd.url, hd.audioUrl, null)
            d.playbackUrl != null -> Triple(d.playbackUrl, null, null)
            hls != null -> Triple(hls, null, "application/x-mpegURL")
            dash != null -> Triple(dash, null, "application/dash+xml")
            else -> return
        }
        player.play(
            listOf(PlayItem(id = "web:" + item.url, uri = uri!!, title = item.title, artist = item.uploader, artwork = item.thumbnail, isVideo = !audioOnly,
                audioUri = audio, startPositionMs = at, subtitles = d.subtitles, headers = d.headers, mimeType = mime)),
            audioOnly = audioOnly,
        )
        if (!audioOnly && isAuto && mime != null) {
            player.setMaxVideoHeight(autoCap)
        } else if (!audioOnly) {
            player.setMaxVideoHeight(Int.MAX_VALUE)
        }
    }

    /** Switches to audio-only so playback continues after leaving the screen. */
    fun playInBackground() {
        val d = (details.value as? LoadState.Success)?.data ?: return
        val st = player.state.value
        if (st.current?.id == "web:" + d.item.url) player.setAudioOnly(true) else play(d, audioOnly = true)
    }

    /** The Listen chip: audio-only on, or back to the video when already listening. */
    fun toggleBackground() {
        val d = (details.value as? LoadState.Success)?.data ?: return
        if (player.state.value.audioOnly) {
            val st = player.state.value
            val same = st.current?.id == "web:" + d.item.url
            // An item started as audio carries an audio-only stream; the video must be loaded again for the picture.
            if (same && st.current?.isVideo == true) player.setAudioOnly(false)
            else {
                val speed = st.speed
                play(d, audioOnly = false, at = player.currentPositionMs)
                player.setSpeed(speed)
            }
        } else {
            playInBackground()
        }
    }

    /** The quality the Auto choice is playing, e.g. "Auto (720p)". */
    fun autoLabel(): String {
        val d = (details.value as? LoadState.Success)?.data ?: return AUTO
        val h = PlaybackTuning.chooseAutoOption(
            d.options, autoCap, com.vidgrab.app.core.common.DeviceCodecs.hasHardwareVp9, com.vidgrab.app.core.media.MediaEngine.hasHardwareAv1,
        )?.height
        return if (h != null) "$AUTO (${h}p)" else AUTO
    }

    /** Watch later: saves the video (or removes it) for the Saved screen. */
    fun toggleSaved() {
        val i = (details.value as? LoadState.Success)?.data?.item ?: return
        viewModelScope.launch {
            if (savedFlow.value) savedVideos.remove(listOf(i.url))
            else savedVideos.save(SavedVideo(i.url, i.title, i.thumbnail, i.uploader, i.durationSec))
        }
    }

    override fun onCleared() {
        // Leaving the page keeps the video in the mini player, like the downloaded player;
        // prefetch for a page nobody is on stops instead of eating network in the background.
        prefetchJob?.cancel()
        prefetchQueue.clear()
        super.onCleared()
    }

    private companion object {
        const val HEAD_VIDEO_BYTES = 1_500_000L
        const val HEAD_AUDIO_BYTES = 256_000L
    }
}

data class ListPageUi(
    val header: MediaItem? = null,
    val banner: String? = null,
    val description: String? = null,
    val items: List<MediaItem> = emptyList(),
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val next: Any? = null,
    /** Fetching every remaining page for "Download all". */
    val loadingAll: Boolean = false,
)

/** Shared by channel and playlist pages. */
class ListPageViewModel(private val media: MediaRepository) : ViewModel() {
    private val _ui = MutableStateFlow(ListPageUi())
    val ui: StateFlow<ListPageUi> = _ui
    private var url = ""
    private var isChannel = true

    fun load(url: String, channel: Boolean) {
        if (this.url == url && _ui.value.error == null) return
        this.url = url; isChannel = channel
        _ui.value = ListPageUi()
        viewModelScope.launch {
            runCatching {
                if (channel) media.channel(url).let { c: ChannelDetails -> ListPageUi(c.item, c.banner, c.description, c.videos.items, false, next = c.videos.nextPage) }
                else media.playlist(url).let { p: PlaylistDetails -> ListPageUi(p.item, null, null, p.videos.items, false, next = p.videos.nextPage) }
            }.onSuccess { _ui.value = it }
                .onFailure { e -> _ui.value = ListPageUi(loading = false, error = FriendlyError.message(e, "Couldn't load this list. Please try again.")) }
        }
    }

    fun retry() { val u = url; url = ""; load(u, isChannel) }

    fun loadMore() {
        val s = _ui.value
        if (s.loading || s.loadingMore || s.next == null) return
        _ui.update { it.copy(loadingMore = true) }
        viewModelScope.launch {
            runCatching { if (isChannel) media.channel(url, s.next).videos else media.playlist(url, s.next).videos }
                .onSuccess { p -> _ui.update { it.copy(items = (it.items + p.items).distinctBy { i -> i.url }, next = p.nextPage, loadingMore = false) } }
                .onFailure { _ui.update { it.copy(loadingMore = false, next = null) } }
        }
    }

    /** Loads every remaining page (up to [MAX_ALL] videos), then hands all videos to [onReady]. */
    fun loadAll(onReady: (List<MediaItem>) -> Unit) {
        if (_ui.value.loadingAll) return
        _ui.update { it.copy(loadingAll = true) }
        viewModelScope.launch {
            var next = _ui.value.next
            while (next != null && _ui.value.items.size < MAX_ALL) {
                val page = runCatching { if (isChannel) media.channel(url, next).videos else media.playlist(url, next).videos }.getOrNull() ?: break
                _ui.update { it.copy(items = (it.items + page.items).distinctBy { i -> i.url }, next = page.nextPage) }
                next = page.nextPage
            }
            _ui.update { it.copy(loadingAll = false) }
            onReady(_ui.value.items.filter { it.kind == ItemKind.VIDEO })
        }
    }

    private companion object {
        const val MAX_ALL = 1000
    }
}
