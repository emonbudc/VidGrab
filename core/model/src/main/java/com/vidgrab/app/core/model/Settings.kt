package com.vidgrab.app.core.model

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Accent palettes the user can pick in Settings → Appearance. */
enum class ThemeAccent(val label: String) {
    ORANGE("Orange"), MINT("Mint"), OCEAN("Ocean"), VIOLET("Violet"), SUNSET("Sunset"), ROSE("Rose"), LIME("Lime"), GOLD("Gold")
}

/** What the player does when a video ends (Settings → Player, and the player's own mode menu). */
enum class VideoEndMode(val label: String) {
    REPEAT_ALL("Play the next video"), AUTOPLAY_OFF("Stop"), REPEAT_ONE("Repeat the video"), SHUFFLE("Play a random video")
}

/** Quality the format sheet selects first. */
enum class PreferredQuality(val label: String) {
    BEST("Best available"), P1080("1080p"), P720("720p"), P480("480p"), AUDIO("Audio only")
}

/** When the next videos may be prefetched (details + stream head) so switching has no gap. */
enum class PrefetchMode(val label: String) {
    WIFI_ONLY("Wi-Fi only"), ALL_NETWORKS("All networks"), OFF("Off")
}

/** Container the format sheet prefers when the site offers more than one. */
enum class PreferredFormat(val label: String) {
    MP4("MP4"), WEBM("WebM"), M4A("M4A audio"), ANY("Any")
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.LIGHT,
    val accent: ThemeAccent = ThemeAccent.OCEAN,
    /** Pure black backgrounds in dark mode (saves battery on OLED screens). */
    val amoled: Boolean = false,
    /** Wallpaper-based colours on Android 12+. */
    val dynamicColor: Boolean = false,
    val downloadDir: String = "",
    val maxTasksWifi: Int = 4,
    val maxTasksMobile: Int = 2,
    /** KB/s, 0 = unlimited. */
    val speedLimitKbps: Int = 0,
    val allowMobileData: Boolean = true,
    val defaultQuality: PreferredQuality = PreferredQuality.P720,
    val defaultFormat: PreferredFormat = PreferredFormat.MP4,
    val notifyProgress: Boolean = true,
    val notifyCompleted: Boolean = true,
    val notifyRecommended: Boolean = true,
    val notifyTools: Boolean = true,
    val toolbarNotification: Boolean = false,
    /** Salted PBKDF2 hash of the vault PIN, never the PIN itself. */
    val vaultPin: String? = null,
    val language: String = "en",
    /** Speed every video starts at (Settings → Player). */
    val playbackSpeed: Float = 1f,
    /** Remember where each video was left (capped list), for resuming and progress bars. */
    val playHistory: Boolean = true,
    /** Reopening a video continues where it was closed. Needs [playHistory]. */
    val resumePlayback: Boolean = true,
    /** Seconds a double tap (and the ±10s buttons) skips. */
    val seekStepSec: Int = 10,
    /** Speed while a finger holds the video. */
    val holdSpeed: Float = 2f,
    /** Master switch for every player gesture; the per-gesture switches below only apply while this is on. */
    val playerGestures: Boolean = true,
    val gestureBrightness: Boolean = true,
    val gestureVolume: Boolean = true,
    val gestureSeek: Boolean = true,
    val gestureHoldSpeed: Boolean = true,
    val gestureDoubleTap: Boolean = true,
    /**
     * The 3-step first-run intro has been seen. Defaults to true so nothing shows before the stored
     * settings load; the data store resolves a missing flag (fresh install vs existing user) on read.
     */
    val onboardingSeen: Boolean = true,
    val videoEndMode: VideoEndMode = VideoEndMode.REPEAT_ONE,
    val keepScreenOn: Boolean = true,
    /** A video's sound keeps playing after leaving the app when it doesn't go to picture-in-picture. */
    val backgroundPlay: Boolean = true,
    /** Leaving a playing video (back or home) keeps it going in a picture-in-picture window. */
    val autoPip: Boolean = true,
    /** Online videos: play the next suggested video when one ends (the player's autoplay switch). */
    val autoplayNext: Boolean = true,
    /** Prefetch the next videos so autoplay/tap-next/swipe starts with no gap. */
    val prefetchMode: PrefetchMode = PrefetchMode.WIFI_ONLY,
    /**
     * Also prefetch a small (256 KB) stream head for the top visible list video
     * on mobile data. Off by default so mobile data is never spent on speculation
     * unasked; only applies when [prefetchMode] is [PrefetchMode.ALL_NETWORKS],
     * and a metered connection / Data Saver still blocks it.
     */
    val mobileHeadPrefetch: Boolean = false,
    /** Preferred caption language tag; blank follows the device language. */
    val subtitleLanguage: String = "",
    /** Save the preferred caption track beside downloaded videos. */
    val downloadSubtitles: Boolean = true,
    /** Turn subtitles on when a video has them. */
    val autoShowSubtitles: Boolean = true,
    /** Crash reports + anonymous usage stats (official builds only). */
    val analyticsEnabled: Boolean = true,
) {
    // Effective gesture switches: the master switch wins over each individual one.
    val brightnessGestureOn: Boolean get() = playerGestures && gestureBrightness
    val volumeGestureOn: Boolean get() = playerGestures && gestureVolume
    val seekGestureOn: Boolean get() = playerGestures && gestureSeek
    val holdSpeedGestureOn: Boolean get() = playerGestures && gestureHoldSpeed
    val doubleTapGestureOn: Boolean get() = playerGestures && gestureDoubleTap
}

/**
 * Resolves the first-run intro flag when it was never stored: an install with any saved settings is an
 * existing user and counts as seen; a completely empty store is a fresh install and gets the intro.
 */
fun onboardingSeenFor(hasExistingData: Boolean, stored: Boolean?): Boolean = stored ?: hasExistingData

data class Site(
    val id: Long = 0,
    val name: String,
    val url: String,
    val builtIn: Boolean = false,
    val position: Int = 0,
)

data class HistoryEntry(
    val id: Long = 0,
    val title: String,
    val url: String,
    val visitedAt: Long = System.currentTimeMillis(),
)

data class Bookmark(
    val id: Long = 0,
    val title: String,
    val url: String,
    val createdAt: Long = System.currentTimeMillis(),
)

/** Where a played video was left. [key] is the file path for local files, the page URL for online videos. */
data class PlayHistoryEntry(
    val key: String,
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val openedAt: Long,
)

/** A video saved with "Watch later". */
data class SavedVideo(
    val url: String,
    val title: String,
    val thumbnail: String?,
    val uploader: String,
    val durationSec: Long,
    val savedAt: Long = System.currentTimeMillis(),
)
