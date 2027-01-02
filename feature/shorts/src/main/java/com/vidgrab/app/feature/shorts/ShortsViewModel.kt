package com.vidgrab.app.feature.shorts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vidgrab.app.core.common.FriendlyError
import com.vidgrab.app.core.common.PlaybackCounters
import com.vidgrab.app.core.data.MediaRepository
import com.vidgrab.app.core.data.SavedVideosRepository
import com.vidgrab.app.core.media.PlayItem
import com.vidgrab.app.core.media.PlaybackTuning
import com.vidgrab.app.core.media.PlayerController
import com.vidgrab.app.core.model.MediaItem
import com.vidgrab.app.core.model.PrefetchMode
import com.vidgrab.app.core.model.SavedVideo
import com.vidgrab.app.core.model.VideoDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ShortsUi(
    val items: List<MediaItem> = emptyList(),
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val currentIndex: Int = 0,
    /** URL whose details failed to load, so its page can offer retry instead of a black box. */
    val failedUrl: String? = null,
)

/**
 * The Shorts swipe feed around the app's single player: the settled page plays (looping),
 * every other page is just its thumbnail. Swiping pauses the old Short at once, cancels
 * its load, and plays the new one — from the details/head prefetch when it landed.
 */
class ShortsViewModel(
    private val media: MediaRepository,
    val player: PlayerController,
    private val savedVideos: SavedVideosRepository,
) : ViewModel() {
    private val _ui = MutableStateFlow(ShortsUi())
    val ui: StateFlow<ShortsUi> = _ui

    private var nextPage: Any? = null
    private var recoveryUrl: String? = null
    private var recoveryTried = false
    private var shortRecovering = false

    private fun isPlayingItem(url: String): Boolean {
        val current = player.state.value.current?.id ?: return false
        if (current == "web:" + url) return true
        val a = com.vidgrab.app.core.common.Urls.youtubeVideoId(current)
        return a != null && a == com.vidgrab.app.core.common.Urls.youtubeVideoId(url)
    }

    init {
        // A refused stream (HTTP 403) recovers once behind the scenes with a
        // fresh hedged extraction; only a second failure shows retry.
        viewModelScope.launch {
            player.state.collect { state ->
                val item = _ui.value.items.getOrNull(_ui.value.currentIndex) ?: return@collect
                if (state.isPlaying) {
                    shortRecovering = false
                    if (recoveryTried && recoveryUrl == item.url) {
                        PlaybackCounters.recordRecovery(true)
                    }
                    recoveryTried = false
                    recoveryUrl = null
                } else if (state.error != null && isPlayingItem(item.url) && !shortRecovering) {
                    if (!recoveryTried || recoveryUrl != item.url) {
                        recoveryTried = true
                        recoveryUrl = item.url
                        shortRecovering = true
                        media.invalidateDetails(item.url)
                        playAt(_ui.value.currentIndex, force = true, recovery = true)
                    } else if (_ui.value.failedUrl != item.url) {
                        PlaybackCounters.recordRecovery(false)
                        _ui.update { it.copy(failedUrl = item.url) }
                    }
                }
            }
        }
    }
    private var started = false
    private var playJob: Job? = null
    private var prefetchJob: Job? = null
    private val prefetchedUrls = mutableSetOf<String>()
    private val currentUrl = MutableStateFlow<String?>(null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val savedFlow: StateFlow<Boolean> = currentUrl
        .flatMapLatest { u -> if (u == null) flowOf(false) else savedVideos.isSaved(u) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun ensureLoaded() {
        if (started) {
            // Coming back to the tab: resume the settled Short if it is still loaded.
            val item = _ui.value.items.getOrNull(_ui.value.currentIndex) ?: return
            if (isPlayingItem(item.url) && !player.state.value.isPlaying) {
                player.resume()
            }
            return
        }
        started = true
        loadFirst()
    }

    fun retry() {
        if (_ui.value.items.isEmpty()) loadFirst() else playAt(_ui.value.currentIndex, force = true)
    }

    private fun loadFirst() {
        _ui.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            runCatching { media.shorts(null) }
                .onSuccess { page ->
                    nextPage = page.nextPage
                    _ui.update {
                        it.copy(
                            items = page.items,
                            loading = false,
                            error = if (page.items.isEmpty()) "No Shorts found right now." else null,
                        )
                    }
                    if (page.items.isNotEmpty()) playAt(0)
                }
                .onFailure { e ->
                    _ui.update {
                        it.copy(loading = false, error = FriendlyError.message(e, "Couldn't load Shorts. Please try again."))
                    }
                }
        }
    }

    fun loadMore() {
        val s = _ui.value
        if (s.loading || s.loadingMore || nextPage == null) return
        _ui.update { it.copy(loadingMore = true) }
        viewModelScope.launch {
            runCatching { media.shorts(nextPage) }
                .onSuccess { page ->
                    nextPage = page.nextPage
                    _ui.update {
                        it.copy(
                            items = (it.items + page.items).distinctBy { i -> i.url },
                            loadingMore = false,
                        )
                    }
                }
                .onFailure { _ui.update { it.copy(loadingMore = false) } }
        }
    }

    /** The pager settled on [index]: that Short plays, everything else stops. */
    fun onPageSelected(index: Int) {
        val s = _ui.value
        if (index !in s.items.indices) return
        if (index >= s.items.lastIndex - 2) loadMore()
        if (index == s.currentIndex && isPlayingItem(s.items[index].url)) {
            if (!player.state.value.isPlaying && !player.state.value.ended) player.resume()
            return
        }
        _ui.update { it.copy(currentIndex = index) }
        playAt(index)
    }

    private fun playAt(index: Int, force: Boolean = false, recovery: Boolean = false) {
        if (!recovery) shortRecovering = false
        val item = _ui.value.items.getOrNull(index) ?: return
        currentUrl.value = item.url
        // Swipe stops the old Short's sound at once; extraction of the new one must
        // never play over it, and a stale load must never win over a newer swipe.
        player.pause()
        PlaybackCounters.markSwitchStart()
        playJob?.cancel()
        prefetchJob?.cancel()
        _ui.update { it.copy(failedUrl = null) }
        playJob = viewModelScope.launch {
            val details = try {
                media.details(item.url, force, hedge = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                shortRecovering = false
                if (_ui.value.currentIndex == index) _ui.update { it.copy(failedUrl = item.url) }
                return@launch
            }
            if (_ui.value.currentIndex != index) return@launch
            playDetails(details)
            prefetchNext(index)
        }
    }

    private fun playDetails(d: VideoDetails) {
        val cap = PlaybackTuning.startCapForBandwidth(player.estimatedBitrateBps()).coerceIn(480, 720)
        val option = PlaybackTuning.chooseAutoOption(
            d.options, cap, com.vidgrab.app.core.common.DeviceCodecs.hasHardwareVp9, com.vidgrab.app.core.media.MediaEngine.hasHardwareAv1,
        )
        val hls = d.hlsUrl?.takeIf { it.isNotBlank() }
        val dash = d.dashUrl?.takeIf { it.isNotBlank() }
        val (uri, audioUri, mimeType) = when {
            hls != null -> Triple(hls, null, "application/x-mpegURL")
            dash != null -> Triple(dash, null, "application/dash+xml")
            option != null -> Triple(option.url, option.audioUrl, null)
            d.playbackUrl != null -> Triple(d.playbackUrl, null, null)
            else -> {
                shortRecovering = false
                _ui.update { it.copy(failedUrl = d.item.url) }
                return
            }
        }
        player.play(
            listOf(
                PlayItem(
                    id = "web:" + d.item.url,
                    uri = uri!!,
                    title = d.item.title,
                    artist = d.item.uploader,
                    artwork = d.item.thumbnail,
                    isVideo = true,
                    audioUri = audioUri,
                    subtitles = d.subtitles,
                    headers = d.headers,
                    loop = true,
                    resume = false,
                    mimeType = mimeType,
                ),
            ),
        )
        player.setMaxVideoHeight(if (mimeType != null) cap else Int.MAX_VALUE)
    }

    /**
     * Warms the next two Shorts: details for both, stream head for the immediate next
     * (Wi-Fi only), so a swipe starts from cache instead of extraction + first segment.
     */
    private fun prefetchNext(index: Int) {
        val mode = player.prefs.prefetchMode
        if (mode == PrefetchMode.OFF) return
        val next = _ui.value.items.drop(index + 1).take(2)
            .filter { prefetchedUrls.add(it.url) }
        if (next.isEmpty()) return
        prefetchJob = viewModelScope.launch {
            try {
                media.prefetchDetails(next.map { it.url }, mode)
                val first = next.first()
                if (media.isOnWifi() && waitForHealthyBuffer()) {
                    val details = runCatching { media.details(first.url) }.getOrNull()
                        ?: return@launch
                    val cap = PlaybackTuning.startCapForBandwidth(player.estimatedBitrateBps())
                        .coerceIn(480, 720)
                    val option = PlaybackTuning.chooseAutoOption(
                        details.options, cap,
                        com.vidgrab.app.core.common.DeviceCodecs.hasHardwareVp9, com.vidgrab.app.core.media.MediaEngine.hasHardwareAv1,
                    )
                    val uri = option?.url ?: details.playbackUrl ?: return@launch
                    val bytes = runCatching {
                        player.prefetchHead(uri, option?.audioUrl, details.headers, HEAD_VIDEO_BYTES, HEAD_AUDIO_BYTES)
                    }.getOrDefault(0)
                    media.recordHeadPrefetch(first.url, bytes)
                }
            } catch (cancelled: CancellationException) {
                prefetchedUrls.removeAll(next.map { it.url }.toSet())
                throw cancelled
            }
        }
    }

    /** Prefetch waits for a healthy buffer so it never steals the playing Short's network. */
    private suspend fun waitForHealthyBuffer(): Boolean {
        var waited = 0L
        while (waited < 20_000) {
            val state = player.state.value
            if (state.error != null) return false
            val ahead = player.bufferedAheadMs()
            val remaining = if (state.durationMs > 0) state.durationMs - state.positionMs else Long.MAX_VALUE
            if (!state.isBuffering && (ahead >= 3_000 || ahead >= remaining - 500)) return true
            delay(400)
            waited += 400
        }
        return false
    }

    fun togglePlay() = player.togglePlay()

    fun toggleSaved() {
        val item = _ui.value.items.getOrNull(_ui.value.currentIndex) ?: return
        viewModelScope.launch {
            if (savedFlow.value) savedVideos.remove(listOf(item.url))
            else savedVideos.save(SavedVideo(item.url, item.title, item.thumbnail, item.uploader, item.durationSec))
        }
    }

    /** Leaving the Shorts tab pauses its video; off-screen media never keeps playing here. */
    fun onLeave() {
        val item = _ui.value.items.getOrNull(_ui.value.currentIndex) ?: return
        if (isPlayingItem(item.url)) player.pause()
        prefetchJob?.cancel()
    }

    override fun onCleared() {
        onLeave()
        super.onCleared()
    }

    private companion object {
        const val HEAD_VIDEO_BYTES = 768_000L
        const val HEAD_AUDIO_BYTES = 128_000L
    }
}
