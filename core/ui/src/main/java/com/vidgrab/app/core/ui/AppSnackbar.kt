package com.vidgrab.app.core.ui

import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch

/**
 * App-level snackbar (UX-003). The app navigation provides one [SnackbarHostState] here and renders
 * [AppSnackbarHost] above the bottom bar / mini player, so any screen can offer Undo for a destructive
 * action without owning a Scaffold of its own. Null outside that host (previews, other activities),
 * where [rememberUndoSnackbar] simply does nothing.
 */
val LocalSnackbarHostState = compositionLocalOf<SnackbarHostState?> { null }

@Composable
fun AppSnackbarHost(hostState: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(hostState, modifier) { data ->
        Snackbar(snackbarData = data)
    }
}

/** Shows [message] with an Undo action; returns true only when the user taps Undo. */
suspend fun SnackbarHostState.showUndoSnackbar(
    message: String,
    actionLabel: String = "Undo",
): Boolean = showSnackbar(
    message = message,
    actionLabel = actionLabel,
    withDismissAction = true,
    duration = SnackbarDuration.Long,
) == SnackbarResult.ActionPerformed

/**
 * Fire-and-forget Undo snackbar for click handlers: `val showUndo = rememberUndoSnackbar()`, then
 * `showUndo("Deleted") { restore() }`. A snackbar already on screen is replaced, so the newest
 * action is always the one that can be undone.
 */
@Composable
fun rememberUndoSnackbar(): (message: String, onUndo: () -> Unit) -> Unit {
    val host = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    return remember(host, scope) {
        { message, onUndo ->
            if (host != null) scope.launch {
                host.currentSnackbarData?.dismiss()
                if (host.showUndoSnackbar(message)) onUndo()
            }
        }
    }
}
