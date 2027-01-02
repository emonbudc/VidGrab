package com.vidgrab.app.core.extractor

import com.vidgrab.app.core.model.ChannelDetails
import com.vidgrab.app.core.model.Comment
import com.vidgrab.app.core.model.DownloadOption
import com.vidgrab.app.core.model.FormatKind
import com.vidgrab.app.core.model.ItemKind
import com.vidgrab.app.core.model.MediaItem
import com.vidgrab.app.core.model.Page
import com.vidgrab.app.core.model.PlaylistDetails
import com.vidgrab.app.core.model.SearchFilter
import com.vidgrab.app.core.model.SubtitleTrack
import com.vidgrab.app.core.model.VideoDetails
import com.vidgrab.app.core.model.subtitleLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.comments.CommentsInfo
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream
import org.schabi.newpipe.extractor.Page as NpPage
import org.schabi.newpipe.extractor.MediaFormat as NpFormat

/** YouTube (and other NewPipe services) implementation built on NewPipeExtractor. */
class NewPipeMediaExtractor(
    client: OkHttpClient,
    language: String = java.util.Locale.getDefault().language.ifBlank { "en" },
) : MediaExtractor {

    private val yt: StreamingService = ServiceList.YouTube

    init {
        NewPipe.init(OkHttpDownloader(client), Localization(language))
    }

    private fun serviceFor(url: String): StreamingService = serviceByHost(url) ?: yt

    /**
     * The service for a native site, chosen by the link's host. NewPipe's own lookup tries every service in turn, and
     * Bandcamp's check fetches the page over the network (custom artist domains): on the main thread that froze the
     * app (an ANR) for links YouTube's handler didn't recognise.
     */
    private fun serviceByHost(url: String): StreamingService? {
        val host = com.vidgrab.app.core.common.Urls.host(url) ?: return null
        fun on(domain: String) = host == domain || host.endsWith(".$domain")
        return when {
            on("youtube.com") || on("youtu.be") -> yt
            on("soundcloud.com") -> ServiceList.SoundCloud
            on("bandcamp.com") -> ServiceList.Bandcamp
            on("media.ccc.de") -> ServiceList.MediaCCC
            else -> null
        }
    }

    /**
     * Only sites with a real native page. (NewPipe's PeerTube handler matches any "/videos/" URL on any domain,
     * which would hijack ordinary websites.)
     */
    private fun isNativeHost(url: String): Boolean {
        val host = com.vidgrab.app.core.common.Urls.host(url) ?: return false
        return NATIVE_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    override fun canHandle(url: String): Boolean = isNativeHost(url) &&
        runCatching { serviceByHost(url)?.getLinkTypeByUrl(url).let { it != null && it != StreamingService.LinkType.NONE } }.getOrDefault(false)

    override fun linkKind(url: String): ItemKind? = if (com.vidgrab.app.core.common.Urls.youtubeVideoId(url) != null) ItemKind.VIDEO
    else if (!isNativeHost(url)) null else runCatching {
        when (serviceByHost(url)?.getLinkTypeByUrl(url)) {
            StreamingService.LinkType.STREAM -> ItemKind.VIDEO
            StreamingService.LinkType.CHANNEL -> ItemKind.CHANNEL
            StreamingService.LinkType.PLAYLIST -> ItemKind.PLAYLIST
            else -> null
        }
    }.getOrNull()

    override suspend fun suggestions(query: String): List<String> = io {
        if (query.isBlank()) emptyList() else yt.suggestionExtractor.suggestionList(query)
    }

    override suspend fun search(query: String, filter: SearchFilter, page: Any?): Page<MediaItem> = io {
        val contentFilter = when (filter) {
            SearchFilter.ALL -> YoutubeSearchQueryHandlerFactory.ALL
            SearchFilter.VIDEOS -> YoutubeSearchQueryHandlerFactory.VIDEOS
            SearchFilter.PLAYLISTS -> YoutubeSearchQueryHandlerFactory.PLAYLISTS
            SearchFilter.CHANNELS -> YoutubeSearchQueryHandlerFactory.CHANNELS
            SearchFilter.MUSIC -> YoutubeSearchQueryHandlerFactory.MUSIC_SONGS
        }
        val handler = yt.searchQHFactory.fromQuery(query, listOf(contentFilter), "")
        if (page == null) {
            val info = SearchInfo.getInfo(yt, handler)
            Page(info.relatedItems.mapNotNull { it.toItem() }, info.nextPage)
        } else {
            val more = SearchInfo.getMoreItems(yt, handler, page as NpPage)
            Page(more.items.mapNotNull { it.toItem() }, more.nextPage)
        }
    }

    private data class DiscoverCursor(val queries: List<String>, val pages: Map<String, NpPage>)

    override suspend fun discover(page: Any?): Page<MediaItem> = coroutineScope {
        val cursor = page as? DiscoverCursor
        val queries = cursor?.queries ?: DISCOVER_QUERIES.shuffled().take(DISCOVER_QUERIES_PER_PAGE)
        val results = queries.map { query ->
            async {
                runCatching {
                    val handler = yt.searchQHFactory.fromQuery(query, listOf(YoutubeSearchQueryHandlerFactory.VIDEOS), "")
                    val previous = cursor?.pages?.get(query)
                    if (previous == null) {
                        val info = io { SearchInfo.getInfo(yt, handler) }
                        Triple(query, info.relatedItems.mapNotNull { it.toItem() }, info.nextPage)
                    } else {
                        val more = io { SearchInfo.getMoreItems(yt, handler, previous) }
                        Triple(query, more.items.mapNotNull { it.toItem() }, more.nextPage)
                    }
                }.getOrNull()
            }
        }.awaitAll().filterNotNull()
        if (queries.isEmpty() || (page == null && results.isEmpty())) error("Couldn't load videos")
        val lists = results.map { (_, items, _) -> items.filter { it.kind == ItemKind.VIDEO && !it.isShort } }
        val mixed = buildList {
            var i = 0
            while (lists.any { i < it.size }) { lists.forEach { l -> l.getOrNull(i)?.let(::add) }; i++ }
        }
        val next = results.mapNotNull { (query, _, np) -> np?.let { query to it } }.toMap()
        Page(mixed.distinctBy { it.url }, if (next.isEmpty()) null else DiscoverCursor(queries, next))
    }

    /** Strips playlist/radio/tracking parameters: watch?v=ID&list=…&pp=… → watch?v=ID. */
    private fun canonicalStreamUrl(url: String): String {
        com.vidgrab.app.core.common.Urls.youtubeVideoId(url)?.let { return "https://www.youtube.com/watch?v=$it" }
        val service = serviceFor(url)
        return runCatching { service.streamLHFactory.let { f -> f.fromId(f.getId(url)).url } }.getOrDefault(url)
    }

    override suspend fun details(url: String): VideoDetails = io {
        val service = serviceFor(url)
        val info = StreamInfo.getInfo(service, canonicalStreamUrl(url))
        val isLive = info.streamType == StreamType.LIVE_STREAM || info.streamType == StreamType.AUDIO_LIVE_STREAM
        val progressive = info.videoStreams.filter { it.isUrl && !it.isVideoOnly }
        val bestProgressive = progressive.filter { it.format == NpFormat.MPEG_4 }.maxByOrNull { it.height }
            ?: progressive.maxByOrNull { it.height }
        val bestAudio = info.audioStreams.filter { it.isUrl }.bestM4a()
        val isShort = com.vidgrab.app.core.common.Urls.isShortsUrl(url) ||
            (info.duration in 1..60 && info.videoStreams.any { it.width in 1 until it.height })
        val item = MediaItem(
            url = info.url,
            title = info.name,
            thumbnail = com.vidgrab.app.core.common.Urls.thumbnailOrFallback(
                info.url, info.thumbnails.best(isShort), isShort,
            ),
            uploader = info.uploaderName.orEmpty(),
            uploaderUrl = info.uploaderUrl,
            uploaderAvatar = info.uploaderAvatars.best(),
            durationSec = info.duration,
            viewCount = info.viewCount,
            uploadDate = info.uploadDate?.offsetDateTime()?.let(::relativeTime) ?: info.textualUploadDate,
            isLive = isLive,
            isShort = isShort,
        )
        VideoDetails(
            item = item,
            description = info.description?.content.orEmpty(),
            tags = info.tags.orEmpty(),
            likeCount = info.likeCount,
            subscriberCount = info.uploaderSubscriberCount,
            uploadDate = info.uploadDate?.offsetDateTime()?.let(::relativeTime) ?: info.textualUploadDate,
            playbackUrl = bestProgressive?.content,
            playbackMime = bestProgressive?.format?.mimeType,
            hlsUrl = info.hlsUrl?.takeIf { it.isNotBlank() },
            dashUrl = info.dashMpdUrl?.takeIf { it.isNotBlank() },
            audioPlaybackUrl = bestAudio?.content,
            options = if (isLive) emptyList() else buildOptions(info),
            related = info.relatedItems.mapNotNull { it.toItem() },
            commentsUrl = info.url,
            subtitles = info.subtitles.mapNotNull { it.toSubtitleTrack(youtube = com.vidgrab.app.core.common.Urls.youtubeVideoId(info.url) != null) },
        )
    }

    /**
     * NewPipe asks YouTube for TTML captions. The same timedtext URL also serves WebVTT, which every player
     * understands, so YouTube tracks are switched to VTT here. Other services keep their own format.
     */
    private fun org.schabi.newpipe.extractor.stream.SubtitlesStream.toSubtitleTrack(youtube: Boolean): SubtitleTrack? {
        val content = content?.takeIf { it.isNotBlank() } ?: return null
        val language = languageTag ?: return null
        val auto = isAutoGenerated
        if (youtube) {
            val vtt = content.replace(Regex("([?&])fmt=[^&]*"), "$1fmt=vtt").let {
                if (it.contains("&fmt=") || it.contains("?fmt=")) it else "$it&fmt=vtt"
            }
            return SubtitleTrack(language, subtitleLabel(language, auto), vtt, "text/vtt", auto)
        }
        val mime = format?.mimeType ?: "text/vtt"
        return SubtitleTrack(language, subtitleLabel(language, auto), content, mime, auto)
    }

    private fun buildOptions(info: StreamInfo): List<DownloadOption> {
        val options = mutableListOf<DownloadOption>()
        val audios = info.audioStreams.filter { it.isUrl }
        val m4a = audios.filter { it.format == NpFormat.M4A }.sortedBy { it.averageBitrate }
        val opus = audios.filter { it.format == NpFormat.WEBMA || it.format == NpFormat.WEBMA_OPUS || it.format == NpFormat.OPUS }.sortedBy { it.averageBitrate }
        m4a.lastOrNull()?.let { options += it.toOption("Fast", "M4A (${it.kbps()}K), best for mobile play", null) }
        m4a.firstOrNull()?.takeIf { m4a.size > 1 }?.let {
            options += it.toOption("M4A (${it.kbps()}K)", "Smaller AAC audio, supported everywhere", "Low")
        }
        opus.lastOrNull()?.let {
            options += it.toOption("Opus (${it.kbps()}K)", "High efficiency audio for Bluetooth speakers, phones, cars", null)
        }

        // Muxed (audio+video) streams are ready to play as-is.
        val muxed = info.videoStreams.filter { it.isUrl && !it.isVideoOnly && it.format == NpFormat.MPEG_4 }
        val bestAudio = m4a.lastOrNull()
        // H.264 at every height it exists; VP9 (and AV1 where the phone plays it) for the heights it doesn't, such as
        // 1440p/4K. They're merged into MP4 by Media3, which takes VP9/AV1 on any Android version.
        fun rank(v: org.schabi.newpipe.extractor.stream.VideoStream): Int {
            val c = v.codec?.lowercase().orEmpty()
            val vp9 = c.startsWith("vp9") || c.startsWith("vp09")
            return when {
                // Hardware VP9 first: same height at ~25-35% less bitrate means less buffering.
                vp9 && com.vidgrab.app.core.common.DeviceCodecs.hasHardwareVp9 -> 0
                c.startsWith("avc") || c.isEmpty() && v.format == NpFormat.MPEG_4 -> 1
                vp9 -> 2
                c.startsWith("av01") && com.vidgrab.app.core.common.DeviceCodecs.canDecodeAv1 -> 3
                else -> 9
            }
        }
        // Audio matched to the picture: a 360p video does not need the best ~128kbps track
        // competing for a weak connection; higher heights keep the best.
        fun audioFor(height: Int): AudioStream? {
            if (m4a.isEmpty()) return bestAudio
            val targetKbps = when {
                height <= 360 -> 48
                height <= 480 -> 70
                else -> Int.MAX_VALUE
            }
            return m4a.firstOrNull { it.averageBitrate >= targetKbps } ?: m4a.last()
        }
        val videoOnly = info.videoOnlyStreams.filter { it.isUrl && rank(it) < 9 }
        // Keyed by height+muxed so a muxed 720p and a lighter VP9 720p can coexist;
        // Auto playback picks between them, the download sheet shows both.
        val byHeight = linkedMapOf<Pair<Int, Boolean>, DownloadOption>()
        muxed.groupBy { it.height }.forEach { (h, list) ->
            // Lightest frame rate first: 720p60 is roughly double the bitrate of 720p30.
            val v = list.sortedWith(compareBy({ rank(it) }, { it.fps })).first()
            byHeight[h to true] = v.toOption(null, 0, info.duration)
        }
        videoOnly.groupBy { it.height }.forEach { (h, list) ->
            val audio = audioFor(h) ?: return@forEach
            val v = list.sortedWith(compareBy({ rank(it) }, { it.fps })).first()
            byHeight[h to false] = v.toOption(audio, audio.size(), info.duration)
        }
        byHeight.values
            .sortedWith(compareBy({ it.height }, { if (it.audioUrl == null) 0 else 1 }))
            .forEach { options += it }
        return options
    }

    private fun AudioStream.toOption(title: String, info: String, label: String?) = DownloadOption(
        id = "a$itag$averageBitrate${format?.suffix}",
        kind = FormatKind.AUDIO,
        title = title,
        info = info,
        ext = if (format == NpFormat.M4A) "m4a" else "webm",
        mimeType = if (format == NpFormat.M4A) "audio/mp4" else "audio/webm",
        url = content,
        sizeBytes = size(),
        bitrate = averageBitrate,
        label = label,
    )

    private fun VideoStream.toOption(audio: AudioStream?, audioSize: Long, durationSec: Long): DownloadOption {
        // Vertical videos (Shorts) are named by their short side, like the YouTube app: 1080x1920 is 1080p.
        val res = if (width in 1 until height) width else height
        val q = "${res}p"
        val title = when {
            res <= 360 -> "Fast ($q)"
            res <= 480 -> "Standard ($q)"
            res <= 720 -> "High quality ($q)"
            res <= 1080 -> "Full HD ($q)"
            res <= 1440 -> "2K ($q)"
            else -> "4K ($q)"
        }
        val desc = when {
            res <= 240 -> "Poor video quality"
            res <= 360 -> "Normal quality, saves data"
            res <= 480 -> "Good quality"
            res <= 720 -> "HD quality"
            else -> "Best quality, larger file"
        }
        return DownloadOption(
            id = "v$itag$height",
            kind = FormatKind.VIDEO,
            title = title,
            info = desc + (if (fps > 30) " · ${fps}fps" else ""),
            ext = "mp4",
            mimeType = "video/mp4",
            url = content,
            audioUrl = audio?.content,
            sizeBytes = size(),
            audioSizeBytes = if (audio != null) audioSize else -1,
            bitrate = if (size() > 0 && durationSec > 0) (size() * 8L / (durationSec * 1000L)).toInt() else 0,
            height = res,
            fps = fps,
            codec = codec.orEmpty(),
            label = when {
                res <= 240 -> "Low"
                res >= 1080 -> "HD"
                else -> null
            },
        )
    }

    private fun AudioStream.kbps() = averageBitrate.takeIf { it > 0 } ?: (bitrate / 1000)
    private fun AudioStream.size(): Long = itagItem?.contentLength?.takeIf { it > 0 } ?: -1
    private fun VideoStream.size(): Long = itagItem?.contentLength?.takeIf { it > 0 } ?: -1
    private fun List<AudioStream>.bestM4a() =
        filter { it.format == NpFormat.M4A }.maxByOrNull { it.averageBitrate } ?: maxByOrNull { it.averageBitrate }

    override suspend fun comments(url: String, page: Any?): Page<Comment> = io {
        val service = serviceFor(url)
        @Suppress("NAME_SHADOWING") val url = canonicalStreamUrl(url)
        if (page == null) {
            val info = CommentsInfo.getInfo(service, url)
            Page(info.relatedItems.map { it.toComment() }, info.nextPage)
        } else {
            val info = CommentsInfo.getInfo(service, url)
            val more = CommentsInfo.getMoreItems(service, info, page as NpPage)
            Page(more.items.map { it.toComment() }, more.nextPage)
        }
    }

    private fun org.schabi.newpipe.extractor.comments.CommentsInfoItem.toComment() = Comment(
        author = uploaderName.orEmpty(),
        authorAvatar = uploaderAvatars.best(),
        text = WebMediaFinder.decodeEntities(commentText?.content.orEmpty().replace(Regex("<br\\s*/?>"), "\n").replace(Regex("<[^>]+>"), "")),
        likeCount = likeCount,
        date = textualUploadDate,
        replyCount = replyCount,
    )

    override suspend fun channel(url: String, page: Any?): ChannelDetails = io {
        val service = serviceFor(url)
        val info = ChannelInfo.getInfo(service, url)
        val item = MediaItem(
            url = info.url, title = info.name, thumbnail = info.avatars.best(), kind = ItemKind.CHANNEL,
            subscriberCount = info.subscriberCount, uploader = info.name,
        )
        val tab = info.tabs.firstOrNull()
        val videos = if (tab == null) Page(emptyList()) else if (page == null) {
            val tabInfo = ChannelTabInfo.getInfo(service, tab)
            Page(tabInfo.relatedItems.mapNotNull { it.toItem() }, tabInfo.nextPage)
        } else {
            val more = ChannelTabInfo.getMoreItems(service, tab, page as NpPage)
            Page(more.items.mapNotNull { it.toItem() }, more.nextPage)
        }
        ChannelDetails(item, info.banners.best(), info.description, videos)
    }

    override suspend fun playlist(url: String, page: Any?): PlaylistDetails = io {
        val service = serviceFor(url)
        if (page == null) {
            val info = PlaylistInfo.getInfo(service, url)
            PlaylistDetails(
                MediaItem(
                    url = info.url, title = info.name, thumbnail = info.thumbnails.best(),
                    uploader = info.uploaderName.orEmpty(), kind = ItemKind.PLAYLIST, streamCount = info.streamCount,
                ),
                Page(info.relatedItems.mapNotNull { it.toItem() }, info.nextPage),
            )
        } else {
            val more = PlaylistInfo.getMoreItems(service, url, page as NpPage)
            PlaylistDetails(MediaItem(url = url, title = "", kind = ItemKind.PLAYLIST), Page(more.items.mapNotNull { it.toItem() }, more.nextPage))
        }
    }

    private fun InfoItem.toItem(): MediaItem? = when (this) {
        is StreamInfoItem -> MediaItem(
            url = url,
            title = name,
            thumbnail = com.vidgrab.app.core.common.Urls.thumbnailOrFallback(
                url, thumbnails.best(isShortFormContent), isShortFormContent,
            ),
            uploader = uploaderName.orEmpty(),
            uploaderUrl = uploaderUrl,
            uploaderAvatar = uploaderAvatars.best(),
            durationSec = duration,
            viewCount = viewCount,
            uploadDate = textualUploadDate,
            isLive = streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM,
            isShort = isShortFormContent,
        )
        is ChannelInfoItem -> MediaItem(
            url = url, title = name, thumbnail = thumbnails.best(), kind = ItemKind.CHANNEL,
            subscriberCount = subscriberCount, streamCount = streamCount, description = description,
        )
        is PlaylistInfoItem -> MediaItem(
            url = url, title = name, thumbnail = thumbnails.best(), kind = ItemKind.PLAYLIST,
            uploader = uploaderName.orEmpty(), streamCount = streamCount,
        )
        else -> null
    }

    private fun List<Image>.best(isShort: Boolean = false): String? =
        maxByOrNull { if (it.height > 0) it.height else it.estimatedResolutionLevel.ordinal * 100 }
            ?.url?.let { highQualityThumbnail(it, isShort) }

    /**
     * Music search (and some related feeds) hand back small album art variants: a 120px ytimg thumbnail or a
     * googleusercontent URL with =w120-h120. Ask for the large variant instead; the UI drops back to smaller sizes
     * when a video has no high-resolution frame.
     */
    private fun highQualityThumbnail(url: String, isShort: Boolean = false): String {
        ytThumbnailVariant.find(url)?.let { match ->
            // Many Shorts have no maxres frame (404); their vertical oar2 frame always exists.
            if (isShort) return url.replaceRange(match.range, "/oar2.jpg")
            if (match.groupValues[1] == "maxresdefault") return url
            return url.replaceRange(match.range, "/maxresdefault.jpg")
        }
        if (!url.contains("lh3.googleusercontent.com")) return url
        return googleImageWidth.replace(url) { m -> m.groupValues[1] + "1440" }
            .let { widened ->
                googleImageHeight.replace(widened) { m -> m.groupValues[1] + "1440" }
            }
            .let { sized ->
                googleImageSquare.replace(sized) { m -> m.groupValues[1] + "1440" }
            }
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun relativeTime(t: java.time.OffsetDateTime): String {
        val d = java.time.Duration.between(t, java.time.OffsetDateTime.now())
        val days = d.toDays()
        fun p(n: Long, unit: String) = "$n $unit${if (n == 1L) "" else "s"} ago"
        return when {
            d.isNegative -> "Upcoming"
            d.toMinutes() < 60 -> p(d.toMinutes().coerceAtLeast(1), "minute")
            d.toHours() < 24 -> p(d.toHours(), "hour")
            days < 7 -> p(days, "day")
            days < 30 -> p(days / 7, "week")
            days < 365 -> p(days / 30, "month")
            else -> p(days / 365, "year")
        }
    }

    private companion object {
        val ytThumbnailVariant = Regex(
            """/(default|mqdefault|hqdefault|sddefault|hq720|maxresdefault)\.(?:jpg|jpeg|png|webp)""",
            RegexOption.IGNORE_CASE,
        )
        val googleImageWidth = Regex("""(=w)\d+""")
        val googleImageHeight = Regex("""(=h)\d+""")
        val googleImageSquare = Regex("""(=s)\d+""")

        /** Broad topics; the feed picks a few at random so it never repeats yesterday's kiosk order. */
        val DISCOVER_QUERIES = listOf(
            "new music", "gaming highlights", "tech review", "movie trailer", "football skills",
            "cooking recipes", "science explained", "travel vlog", "comedy sketch", "documentary",
            "space facts", "car review", "fitness workout", "art process", "street food",
            "wildlife", "history explained", "diy build", "photography tips", "stand up comedy",
            "anime edit", "bollywood songs", "lofi beats", "live concert", "product design",
            "coding tutorial", "nature 4k", "urban exploration", "sports highlights", "news explainer",
            "magic tricks", "guitar cover", "dance choreography", "makeup tutorial", "home workout",
            "language learning", "book review", "podcast clip", "drone footage", "slow motion",
            "kinetic sand", "woodworking", "mechanical keyboard", "retro gaming", "movie analysis",
            "celebrity interview", "street interview", "experiment", "restoration", "miniature cooking",
        )
        const val DISCOVER_QUERIES_PER_PAGE = 3
        val NATIVE_HOSTS = listOf("youtube.com", "youtu.be", "soundcloud.com", "bandcamp.com", "media.ccc.de")
    }
}
