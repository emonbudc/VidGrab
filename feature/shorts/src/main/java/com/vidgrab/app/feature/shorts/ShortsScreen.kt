package com.vidgrab.app.feature.shorts

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vidgrab.app.core.designsystem.LocalBottomBarHeight
import com.vidgrab.app.core.designsystem.icon.QtIcons
import com.vidgrab.app.core.downloadsheet.DownloadSheetController
import com.vidgrab.app.core.model.MediaItem
import com.vidgrab.app.core.playerui.MediaVideoSurface
import com.vidgrab.app.core.playerui.PlayerSpinner
import com.vidgrab.app.core.ui.FallbackImage
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

/**
 * YouTube-style Shorts: one full-screen vertical video per page, swipe for the next.
 * Only the settled page holds the player surface; neighbours show their thumbnail, so
 * the layout never jumps and off-screen Shorts never play.
 */
@Composable
fun ShortsScreen() {
    val vm = koinViewModel<ShortsViewModel>()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val sheet = koinInject<DownloadSheetController>()
    val context = LocalContext.current

    LaunchedEffect(Unit) { vm.ensureLoaded() }
    DisposableEffect(Unit) {
        onDispose { vm.onLeave() }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            ui.loading && ui.items.isEmpty() -> {
                PlayerSpinner(Modifier.align(Alignment.Center))
            }
            ui.items.isEmpty() -> {
                Column(
                    Modifier.align(Alignment.Center).padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(QtIcons.Bolt, null, tint = Color.White.copy(alpha = 0.6f), modifier = Modifier.size(48.dp))
                    Spacer(Modifier.height(16.dp))
                    Text(
                        ui.error ?: "No Shorts found right now.",
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = vm::retry) { Text("Try again") }
                }
            }
            else -> {
                val pagerState = rememberPagerState { ui.items.size }
                LaunchedEffect(pagerState) {
                    snapshotFlow { pagerState.settledPage }.collect { vm.onPageSelected(it) }
                }
                VerticalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    val item = ui.items[page]
                    ShortsPage(
                        item = item,
                        active = page == ui.currentIndex,
                        failed = ui.failedUrl == item.url,
                        vm = vm,
                        onDownload = { sheet.open(item) },
                        onShare = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, item.url)
                            }
                            context.startActivity(Intent.createChooser(send, null))
                        },
                        onRetry = vm::retry,
                    )
                }
            }
        }
        Text(
            "Shorts",
            color = Color.White,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.TopStart).padding(start = 16.dp, top = 16.dp),
        )
    }
}

@Composable
private fun ShortsPage(
    item: MediaItem,
    active: Boolean,
    failed: Boolean,
    vm: ShortsViewModel,
    onDownload: () -> Unit,
    onShare: () -> Unit,
    onRetry: () -> Unit,
) {
    val playerState by vm.player.state.collectAsStateWithLifecycle()
    val saved by vm.savedFlow.collectAsStateWithLifecycle()
    // Compare by video id, not URL string: the feed's link (shorts/… or
    // watch?…&params) and the extractor's canonical link differ, and the old
    // string match stayed false forever — the spinner never left even while
    // the Short was playing.
    val currentId = com.vidgrab.app.core.common.Urls.youtubeVideoId(playerState.current?.id)
    val isCurrent = playerState.current?.id == "web:" + item.url ||
        (currentId != null && currentId == com.vidgrab.app.core.common.Urls.youtubeVideoId(item.url))
    val bottomPad = LocalBottomBarHeight.current

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { if (active) vm.togglePlay() },
    ) {
        // Thumbnail first: the page is never a black/grey box while the stream loads,
        // and the fixed full-screen frame means no layout jump when video arrives.
        FallbackImage(item.thumbnail, Modifier.fillMaxSize(), ContentScale.Crop)
        if (active) {
            MediaVideoSurface(
                controller = vm.player,
                modifier = Modifier.fillMaxSize(),
                resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            )
        }
        if (active && isCurrent && !playerState.isPlaying && !playerState.isBuffering && playerState.error == null && !failed) {
            Box(
                Modifier.align(Alignment.Center).size(72.dp).clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.35f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(QtIcons.Play, "Play", tint = Color.White, modifier = Modifier.size(44.dp))
            }
        }
        // Loading overlay: staged like the main player, and it leaves the
        // moment the Short is actually playing (first frame rendered) —
        // never stuck over a playing video, loop or swipe alike.
        val loadingNow = active && !failed && playerState.error == null && !playerState.isPlaying &&
            (playerState.isBuffering || !isCurrent)
        var spinnerVisible by remember(item.url) { mutableStateOf(false) }
        LaunchedEffect(loadingNow, item.url) {
            if (loadingNow) {
                delay(600)
                spinnerVisible = true
            } else {
                spinnerVisible = false
            }
        }
        androidx.compose.animation.AnimatedVisibility(
            spinnerVisible && loadingNow,
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(150)),
            modifier = Modifier.align(Alignment.Center),
        ) {
            PlayerSpinner()
        }
        if (active && failed) {
            Column(
                Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("This Short can't be played.", color = Color.White, style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onRetry) { Text("Try again") }
            }
        }
        // Right action rail: 48dp targets, clear of the bottom bar.
        Column(
            Modifier.align(Alignment.BottomEnd)
                .padding(end = 8.dp, bottom = bottomPad + 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            RailButton(QtIcons.Download, "Download", onDownload)
            RailButton(
                if (active && saved) QtIcons.Bookmark else QtIcons.BookmarkBorder,
                if (active && saved) "Saved" else "Save",
            ) { if (active) vm.toggleSaved() }
            RailButton(QtIcons.Share, "Share", onShare)
        }
        Column(
            Modifier.align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 16.dp, end = 80.dp, bottom = bottomPad + 24.dp),
        ) {
            if (item.uploader.isNotBlank()) {
                Text(
                    item.uploader,
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
            }
            Text(
                item.title,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RailButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(48.dp).clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.35f))
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, label, tint = Color.White, modifier = Modifier.size(26.dp))
        }
        Spacer(Modifier.height(4.dp))
        Text(label, color = Color.White, style = MaterialTheme.typography.labelSmall)
    }
}
