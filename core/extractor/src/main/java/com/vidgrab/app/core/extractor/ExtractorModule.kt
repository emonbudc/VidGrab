package com.vidgrab.app.core.extractor

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import org.koin.dsl.module
import java.util.Locale
import java.util.concurrent.TimeUnit

val extractorModule = module {
    single {
        // Phase 1 speed: extraction is the dominant tap-to-frame cost, so a dead
        // connection must fail (and fall back) in seconds, not half a minute.
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            // Phase 3: extraction, playback (derived client, same pool) and the
            // startup warm-up share connections; keep them alive a little longer
            // than the 5-minute default so a warmed connection survives browsing.
            .connectionPool(ConnectionPool(8, 10, TimeUnit.MINUTES))
            .build()
    }
    single { ConnectionWarmer(get()) }
    single { NewPipeMediaExtractor(get(), Locale.getDefault().language.ifBlank { "en" }) }
    single<MediaExtractor> { get<NewPipeMediaExtractor>() }
    single<AccountFeed> { YouTubeAccountFeed(get(), Locale.getDefault().language.ifBlank { "en" }) }
    single { WebMediaFinder(get()) }
    single { HlsClient(get()) }
    single { StreamResolver(get(), get()) }
}
