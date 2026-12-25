package com.vidgrab.app.core.datastore

import android.content.Context
import android.os.Environment
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.vidgrab.app.core.model.AppSettings
import com.vidgrab.app.core.model.PreferredFormat
import com.vidgrab.app.core.model.PrefetchMode
import com.vidgrab.app.core.model.PreferredQuality
import com.vidgrab.app.core.model.ThemeAccent
import com.vidgrab.app.core.model.ThemeMode
import com.vidgrab.app.core.model.onboardingSeenFor
import com.vidgrab.app.core.model.VideoEndMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import java.io.File

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore("settings")

class SettingsDataSource(private val context: Context) {
    private object K {
        val theme = stringPreferencesKey("theme")
        val accent = stringPreferencesKey("accent")
        val amoled = booleanPreferencesKey("amoled")
        val dynamic = booleanPreferencesKey("dynamic_color")
        val dir = stringPreferencesKey("download_dir")
        val wifiTasks = intPreferencesKey("max_wifi")
        val mobileTasks = intPreferencesKey("max_mobile")
        val speed = intPreferencesKey("speed_limit")
        val mobileData = booleanPreferencesKey("mobile_data")
        val defaultQuality = stringPreferencesKey("default_quality")
        val defaultFormat = stringPreferencesKey("default_format")
        val nProgress = booleanPreferencesKey("n_progress")
        val nCompleted = booleanPreferencesKey("n_completed")
        val nRecommended = booleanPreferencesKey("n_recommended")
        val nTools = booleanPreferencesKey("n_tools")
        val toolbar = booleanPreferencesKey("toolbar")
        val pin = stringPreferencesKey("vault_pin")
        val language = stringPreferencesKey("language")
        val legacyRegion = stringPreferencesKey("region")
        val playbackSpeed = floatPreferencesKey("playback_speed")
        val legacyOnboarded = booleanPreferencesKey("onboarded")
        val analytics = booleanPreferencesKey("analytics")
        val playHistory = booleanPreferencesKey("play_history")
        val resume = booleanPreferencesKey("resume_playback")
        val seekStep = intPreferencesKey("seek_step")
        val holdSpeed = floatPreferencesKey("hold_speed")
        val gBrightness = booleanPreferencesKey("g_brightness")
        val gVolume = booleanPreferencesKey("g_volume")
        val gSeek = booleanPreferencesKey("g_seek")
        val gHold = booleanPreferencesKey("g_hold")
        val gDoubleTap = booleanPreferencesKey("g_double_tap")
        val gMaster = booleanPreferencesKey("g_master")
        val onboardingSeen = booleanPreferencesKey("onboarding_seen")
        val endMode = stringPreferencesKey("video_end_mode")
        val keepScreenOn = booleanPreferencesKey("keep_screen_on")
        val backgroundPlay = booleanPreferencesKey("background_play")
        val autoPip = booleanPreferencesKey("auto_pip")
        val autoplayNext = booleanPreferencesKey("autoplay_next")
        val prefetchMode = stringPreferencesKey("prefetch_mode")
        val mobileHeadPrefetch = booleanPreferencesKey("mobile_head_prefetch")
        val subtitleLanguage = stringPreferencesKey("subtitle_language")
        val downloadSubtitles = booleanPreferencesKey("download_subtitles")
        val autoShowSubtitles = booleanPreferencesKey("auto_show_subtitles")
        val defaultToggles = booleanPreferencesKey("default_toggles_enabled")
    }

    val defaultDownloadDir: String
        get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "VidGrab").absolutePath

    val settings: Flow<AppSettings> = context.dataStore.data
        .onStart {
            context.dataStore.edit { p ->
                // Before any defaults are written below: an empty store is a fresh install (show the
                // intro), a store with saved settings is an existing user (never show it).
                if (!p.contains(K.onboardingSeen)) p[K.onboardingSeen] = onboardingSeenFor(p.asMap().isNotEmpty(), null)
                if (p.contains(K.legacyRegion)) p.remove(K.legacyRegion)
                if (p.contains(K.legacyOnboarded)) p.remove(K.legacyOnboarded)
                if (p[K.defaultToggles] != true) {
                    p[K.keepScreenOn] = true
                    p[K.autoPip] = true
                    p[K.backgroundPlay] = true
                    p[K.defaultToggles] = true
                }
            }
        }
        .map(::settingsFrom)

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val old = settingsFrom(p)
            val s = transform(old)
            p[K.theme] = s.themeMode.name
            p[K.accent] = s.accent.name
            p[K.amoled] = s.amoled
            p[K.dynamic] = s.dynamicColor
            p[K.dir] = s.downloadDir
            p[K.wifiTasks] = s.maxTasksWifi
            p[K.mobileTasks] = s.maxTasksMobile
            p[K.speed] = s.speedLimitKbps
            p[K.mobileData] = s.allowMobileData
            p[K.defaultQuality] = s.defaultQuality.name
            p[K.defaultFormat] = s.defaultFormat.name
            p[K.nProgress] = s.notifyProgress
            p[K.nCompleted] = s.notifyCompleted
            p[K.nRecommended] = s.notifyRecommended
            p[K.nTools] = s.notifyTools
            p[K.toolbar] = s.toolbarNotification
            if (s.vaultPin == null) p.remove(K.pin) else p[K.pin] = s.vaultPin!!
            p[K.language] = s.language
            p[K.playbackSpeed] = s.playbackSpeed
            p[K.analytics] = s.analyticsEnabled
            p[K.playHistory] = s.playHistory
            p[K.resume] = s.resumePlayback
            p[K.seekStep] = s.seekStepSec
            p[K.holdSpeed] = s.holdSpeed
            p[K.gBrightness] = s.gestureBrightness
            p[K.gVolume] = s.gestureVolume
            p[K.gSeek] = s.gestureSeek
            p[K.gHold] = s.gestureHoldSpeed
            p[K.gDoubleTap] = s.gestureDoubleTap
            p[K.gMaster] = s.playerGestures
            p[K.onboardingSeen] = s.onboardingSeen
            p[K.endMode] = s.videoEndMode.name
            p[K.keepScreenOn] = s.keepScreenOn
            p[K.backgroundPlay] = s.backgroundPlay
            p[K.autoPip] = s.autoPip
            p[K.autoplayNext] = s.autoplayNext
            p[K.prefetchMode] = s.prefetchMode.name
            p[K.mobileHeadPrefetch] = s.mobileHeadPrefetch
            p[K.subtitleLanguage] = s.subtitleLanguage
            p[K.downloadSubtitles] = s.downloadSubtitles
            p[K.autoShowSubtitles] = s.autoShowSubtitles
        }
    }

    private fun settingsFrom(p: Preferences) = AppSettings(
        themeMode = p[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.LIGHT,
        accent = p[K.accent]?.let { runCatching { ThemeAccent.valueOf(it) }.getOrNull() } ?: ThemeAccent.OCEAN,
        amoled = p[K.amoled] ?: false,
        dynamicColor = p[K.dynamic] ?: false,
        downloadDir = p[K.dir] ?: defaultDownloadDir,
        maxTasksWifi = p[K.wifiTasks] ?: 4,
        maxTasksMobile = p[K.mobileTasks] ?: 2,
        speedLimitKbps = p[K.speed] ?: 0,
        allowMobileData = p[K.mobileData] ?: true,
        defaultQuality = p[K.defaultQuality]?.let { runCatching { PreferredQuality.valueOf(it) }.getOrNull() } ?: PreferredQuality.P720,
        defaultFormat = p[K.defaultFormat]?.let { runCatching { PreferredFormat.valueOf(it) }.getOrNull() } ?: PreferredFormat.MP4,
        notifyProgress = p[K.nProgress] ?: true,
        notifyCompleted = p[K.nCompleted] ?: true,
        notifyRecommended = p[K.nRecommended] ?: true,
        notifyTools = p[K.nTools] ?: true,
        toolbarNotification = p[K.toolbar] ?: false,
        vaultPin = p[K.pin],
        language = p[K.language] ?: "en",
        playbackSpeed = p[K.playbackSpeed] ?: 1f,
        analyticsEnabled = p[K.analytics] ?: true,
        playHistory = p[K.playHistory] ?: true,
        resumePlayback = p[K.resume] ?: true,
        seekStepSec = p[K.seekStep] ?: 10,
        holdSpeed = p[K.holdSpeed] ?: 2f,
        gestureBrightness = p[K.gBrightness] ?: true,
        gestureVolume = p[K.gVolume] ?: true,
        gestureSeek = p[K.gSeek] ?: true,
        gestureHoldSpeed = p[K.gHold] ?: true,
        gestureDoubleTap = p[K.gDoubleTap] ?: true,
        playerGestures = p[K.gMaster] ?: true,
        onboardingSeen = onboardingSeenFor(p.asMap().isNotEmpty(), p[K.onboardingSeen]),
        videoEndMode = p[K.endMode]?.let { runCatching { VideoEndMode.valueOf(it) }.getOrNull() } ?: VideoEndMode.REPEAT_ONE,
        keepScreenOn = p[K.keepScreenOn] ?: true,
        backgroundPlay = p[K.backgroundPlay] ?: true,
        autoPip = p[K.autoPip] ?: true,
        autoplayNext = p[K.autoplayNext] ?: true,
        prefetchMode = p[K.prefetchMode]?.let { runCatching { PrefetchMode.valueOf(it) }.getOrNull() } ?: PrefetchMode.WIFI_ONLY,
        mobileHeadPrefetch = p[K.mobileHeadPrefetch] ?: false,
        subtitleLanguage = p[K.subtitleLanguage] ?: "",
        downloadSubtitles = p[K.downloadSubtitles] ?: true,
        autoShowSubtitles = p[K.autoShowSubtitles] ?: true,
    )
}

val datastoreModule = module {
    single { SettingsDataSource(androidContext()) }
}
