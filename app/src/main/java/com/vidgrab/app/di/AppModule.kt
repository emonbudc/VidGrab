package com.vidgrab.app.di

import com.vidgrab.app.navigation.UrlRouter
import com.vidgrab.app.BuildConfig
import com.vidgrab.app.core.data.StreamHeadPrefetcher
import com.vidgrab.app.prefetch.AppStreamHeadPrefetcher
import org.koin.core.qualifier.named
import org.koin.dsl.module

val appModule = module {
    single(named("updateUrl")) { BuildConfig.UPDATE_API_URL }
    single { UrlRouter(get(), get()) }
    // List-screen small-head prefetch (Phase 3); needs the player, so it lives
    // in the app module behind the core:data interface.
    single<StreamHeadPrefetcher> { AppStreamHeadPrefetcher(get(), get()) }
}
