package com.vidgrab.app.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vidgrab.app.core.model.PreferredFormat
import com.vidgrab.app.core.model.PreferredQuality
import com.vidgrab.app.core.designsystem.QtCard
import com.vidgrab.app.core.designsystem.QtTopBar
import com.vidgrab.app.core.designsystem.icon.QtIcons
import com.vidgrab.app.core.common.Permissions
import android.os.Build
import android.os.Environment
import org.koin.compose.viewmodel.koinViewModel
import java.io.File

private fun speedLabel(kbps: Int) = when {
    kbps <= 0 -> "Unlimited"
    kbps >= 1024 -> "${kbps / 1024} MB/s"
    else -> "$kbps KB/s"
}

private fun qualityLabel(q: PreferredQuality) = when (q) {
    PreferredQuality.BEST -> "Best available"
    PreferredQuality.P1080 -> "1080p"
    PreferredQuality.P720 -> "720p"
    PreferredQuality.P480 -> "480p"
    PreferredQuality.AUDIO -> "Audio only"
}

private fun formatLabel(f: PreferredFormat) = when (f) {
    PreferredFormat.MP4 -> "MP4"
    PreferredFormat.WEBM -> "WebM"
    PreferredFormat.M4A -> "M4A"
    PreferredFormat.ANY -> "Auto"
}

private val speedSteps = listOf(0, 128, 256, 512, 1024, 2048, 5120)

@Composable
fun DownloadSettingsScreen(onBack: () -> Unit) {
    val vm = koinViewModel<SettingsViewModel>()
    val s by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var allFiles by remember { mutableStateOf(Permissions.allFilesAccess()) }
    val allFilesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        allFiles = Permissions.allFilesAccess()
    }
    var dialog by remember { mutableStateOf<String?>(null) }
    Scaffold(topBar = { QtTopBar("Download settings", onBack) }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())) {
            GroupLabel("New downloads")
            QtCard {
                NavRow(QtIcons.Hd, "Preferred quality", trailing = qualityLabel(s.defaultQuality)) { dialog = "quality" }
                RowDivider()
                NavRow(QtIcons.Movie, "Preferred format", trailing = formatLabel(s.defaultFormat)) { dialog = "format" }
            }
            GroupLabel("Storage")
            QtCard {
                NavRow(QtIcons.Folder, "Download path", s.downloadDir.removePrefix("/storage/emulated/0")) { dialog = "path" }
                if (Build.VERSION.SDK_INT >= 30) {
                    RowDivider()
                    NavRow(
                        QtIcons.Folder, "All files access",
                        if (allFiles) "Granted · public folders are writable" else "Needed to save into public Downloads; without it files stay in app storage",
                        trailing = if (allFiles) "GRANTED" else "GRANT",
                    ) { runCatching { allFilesLauncher.launch(Permissions.allFilesAccessIntent(context)) } }
                }
            }
            GroupLabel("Network")
            QtCard {
                NavRow(QtIcons.Downloading, "Max download tasks", "Wi-Fi: ${s.maxTasksWifi} tasks · Mobile data: ${s.maxTasksMobile} tasks") { dialog = "tasks" }
                RowDivider()
                NavRow(QtIcons.Speed, "Download speed limit", speedLabel(s.speedLimitKbps)) { dialog = "speed" }
                RowDivider()
                SwitchRow("Download via mobile data", "Media will be downloaded using cellular data", s.allowMobileData, QtIcons.SignalCellular) { v ->
                    vm.update { it.copy(allowMobileData = v) }
                }
            }
        }
    }
    when (dialog) {
        "quality" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Preferred quality") },
            text = {
                Column {
                    Text(
                        "Picked by default in the download sheet. You can still change it per download.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    PreferredQuality.entries.forEach { q ->
                        RadioRow(qualityLabel(q), s.defaultQuality == q) {
                            vm.update { it.copy(defaultQuality = q) }
                            dialog = null
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text("Close") } },
        )
        "format" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Preferred format") },
            text = {
                Column {
                    Text(
                        "Auto keeps the original stream. Some qualities only exist in one container.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    PreferredFormat.entries.forEach { f ->
                        RadioRow(formatLabel(f), s.defaultFormat == f) {
                            vm.update { it.copy(defaultFormat = f) }
                            dialog = null
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text("Close") } },
        )
        "path" -> {
            val options = listOf(
                vm.defaultDir,
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "VidGrab").absolutePath,
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "VidGrab").absolutePath,
                File(Environment.getExternalStorageDirectory(), "VidGrab").absolutePath,
            )
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text("Download path") },
                text = {
                    Column {
                        options.forEach { p -> RadioRow(p.removePrefix("/storage/emulated/0"), s.downloadDir == p) { vm.update { it.copy(downloadDir = p) }; dialog = null } }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = null }) { Text("Close") } },
            )
        }
        "tasks" -> {
            var wifi by remember { mutableFloatStateOf(s.maxTasksWifi.toFloat()) }
            var mobile by remember { mutableFloatStateOf(s.maxTasksMobile.toFloat()) }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text("Max download tasks") },
                text = {
                    Column {
                        Text("Wi-Fi: ${wifi.toInt()} tasks")
                        Slider(wifi, { wifi = it }, valueRange = 1f..8f, steps = 6)
                        Text("Mobile data: ${mobile.toInt()} tasks")
                        Slider(mobile, { mobile = it }, valueRange = 1f..8f, steps = 6)
                        Text("Notice: Turning up this number might slow down your phone.", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = { TextButton(onClick = { vm.update { it.copy(maxTasksWifi = wifi.toInt(), maxTasksMobile = mobile.toInt()) }; dialog = null }) { Text("OK") } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
            )
        }
        "speed" -> {
            var idx by remember { mutableFloatStateOf(speedSteps.indexOf(s.speedLimitKbps).coerceAtLeast(0).toFloat()) }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text("Download speed limit") },
                text = {
                    Column {
                        Text("If your phone gets slow while downloading, please reduce the limit.", style = MaterialTheme.typography.bodySmall)
                        Text(speedLabel(speedSteps[idx.toInt()]), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
                        Slider(idx, { idx = it }, valueRange = 0f..(speedSteps.size - 1).toFloat(), steps = speedSteps.size - 2)
                    }
                },
                confirmButton = { TextButton(onClick = { vm.update { it.copy(speedLimitKbps = speedSteps[idx.toInt()]) }; dialog = null }) { Text("OK") } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
            )
        }
    }
}

@Composable
fun NotificationSettingsScreen(onBack: () -> Unit) {
    val vm = koinViewModel<SettingsViewModel>()
    val s by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Turning a notification on while Android blocks them asks for the permission right away (UX-013);
    // if it is denied, the banner below explains the Settings path.
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    fun requestNotificationsIfNeeded(enabling: Boolean) {
        if (!enabling || Permissions.notifications.isEmpty()) return
        if (!Permissions.granted(context, Permissions.notifications)) {
            notificationLauncher.launch(Permissions.notifications)
        }
    }
    Scaffold(topBar = { QtTopBar("Notifications", onBack) }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            NotificationPermissionBanner()
            GroupLabel("Download notifications")
            QtCard {
                SwitchRow("Download progress", "Notify me of download progress", s.notifyProgress, QtIcons.Downloading) { v ->
                    requestNotificationsIfNeeded(v); vm.update { it.copy(notifyProgress = v) }
                }
                RowDivider()
                SwitchRow("Download completed", "Notify me when download is complete", s.notifyCompleted, QtIcons.CheckCircle) { v ->
                    requestNotificationsIfNeeded(v); vm.update { it.copy(notifyCompleted = v) }
                }
            }
            GroupLabel("Push notifications")
            QtCard {
                SwitchRow("Recommended content", "Notify me of videos and music I might like", s.notifyRecommended, QtIcons.Star) { v ->
                    requestNotificationsIfNeeded(v); vm.update { it.copy(notifyRecommended = v) }
                }
                RowDivider()
                SwitchRow("Tool notifications", "Notify me when new tools are released", s.notifyTools, QtIcons.Bolt) { v ->
                    requestNotificationsIfNeeded(v); vm.update { it.copy(notifyTools = v) }
                }
            }
        }
    }
}

@Composable
fun ThemeSettingsScreen(onBack: () -> Unit) = AppearanceScreen(onBack)

/** Shown on Android 13+ when notifications are blocked; opens the system screen to allow them. */
@Composable
fun NotificationPermissionBanner() {
    val context = LocalContext.current
    if (android.os.Build.VERSION.SDK_INT < 33) return
    var granted by remember { mutableStateOf(true) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        granted = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        onPauseOrDispose {}
    }
    if (granted) return
    androidx.compose.foundation.layout.Row(
        Modifier.padding(16.dp).fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f)).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.Icon(QtIcons.Notifications, null, tint = MaterialTheme.colorScheme.error)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text("Notifications are off", style = MaterialTheme.typography.titleSmall)
            Text(
                "Android is blocking VidGrab notifications, so download progress and completion alerts " +
                    "won't show even with the switches below on. Allow notifications in system settings to fix it.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = {
            context.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }) { Text("Open settings") }
    }
}
