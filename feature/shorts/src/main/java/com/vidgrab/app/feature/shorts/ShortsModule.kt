package com.vidgrab.app.feature.shorts

import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

val shortsModule = module {
    viewModel { ShortsViewModel(get(), get(), get()) }
}
