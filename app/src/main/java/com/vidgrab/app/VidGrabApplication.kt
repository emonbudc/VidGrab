package com.vidgrab.app

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.crossfade
import coil3.video.VideoFrameDecoder
import com.vidgrab.app.core.data.LibraryRepository
import com.vidgrab.app.core.analytics.Analytics
import com.vidgrab.app.core.analytics.analyticsModule
import com.vidgrab.app.core.data.SettingsRepository
import com.vidgrab.app.core.data.dataModule
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.vidgrab.app.core.download.DownloadManager
import com.vidgrab.app.core.download.downloadModule
import com.vidgrab.app.core.downloadsheet.downloadSheetModule
import com.vidgrab.app.core.media.mediaModule
import com.vidgrab.app.core.update.updateModule
import com.vidgrab.app.core.ytdlp.YtDlpExtractor
import com.vidgrab.app.core.ytdlp.ytDlpModule
import com.vidgrab.app.di.featureModules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class VidGrabApplication : Application(), SingletonImageLoader.Factory {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        WebViewSession.install()
        startKoin {
            androidContext(this@VidGrabApplication)
            modules(analyticsModule, updateModule, dataModule, downloadModule, mediaModule, downloadSheetModule, ytDlpModule)
            modules(featureModules)
        }
        get<DownloadManager>().start()
        appScope.launch {
            // Phase 3: warm DNS + pooled TLS connections for YouTube/thumbnail
            // hosts so the first extraction/play skips the handshake. Gated by
            // the prefetch setting — Off never warms, Wi-Fi only waits for
            // Wi-Fi — so mobile data is not spent unasked.
            val mode = get<SettingsRepository>().current().prefetchMode
            val allowed = when (mode) {
                com.vidgrab.app.core.model.PrefetchMode.OFF -> false
                com.vidgrab.app.core.model.PrefetchMode.WIFI_ONLY ->
                    get<com.vidgrab.app.core.data.MediaRepository>().isOnWifi()
                com.vidgrab.app.core.model.PrefetchMode.ALL_NETWORKS -> true
            }
            if (allowed) {
                val warmer = get<com.vidgrab.app.core.extractor.ConnectionWarmer>()
                warmer.warmDns()
                warmer.warmConnections()
            }
        }
        appScope.launch {
            // Respect Settings → Privacy (crash reports + anonymous usage).
            val analytics = get<Analytics>()
            get<SettingsRepository>().settings.map { it.analyticsEnabled }.distinctUntilChanged().collect(analytics::setEnabled)
        }
        appScope.launch {
            val library = get<LibraryRepository>()
            library.migrateVault()
            library.purgeExpiredTrash()
            // Files already in the download folder (e.g. after a reinstall) show up in the library again.
            library.importFolder(get<SettingsRepository>().current().downloadDir)
        }
        appScope.launch {
            // Unpack the site engine in the background, then refresh its site support every few days.
            val ytdlp = get<YtDlpExtractor>()
            ytdlp.init()
            val prefs = getSharedPreferences("engine", MODE_PRIVATE)
            // Daily check (cheap: a conditional request that returns 304 when nothing changed).
            if (System.currentTimeMillis() - prefs.getLong("updated", 0) > 24L * 60 * 60 * 1000) {
                ytdlp.update()?.let { prefs.edit().putLong("updated", System.currentTimeMillis()).putString("version", it).apply() }
            }
        }
    }

    override fun newImageLoader(context: PlatformContext) = ImageLoader.Builder(context)
        .components { add(VideoFrameDecoder.Factory()) }
        .crossfade(true)
        .build()
}
