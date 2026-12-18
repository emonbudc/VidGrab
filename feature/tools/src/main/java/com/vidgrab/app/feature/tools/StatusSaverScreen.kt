package com.vidgrab.app.feature.tools

import com.vidgrab.app.core.designsystem.QtIconButton
import com.vidgrab.app.core.designsystem.icon.QtIcons
import com.vidgrab.app.core.designsystem.icon.BrandIcons
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.vidgrab.app.core.common.Permissions
import com.vidgrab.app.core.designsystem.PillButton
import com.vidgrab.app.core.designsystem.QtTopBar
import com.vidgrab.app.core.ui.EmptyBox
import com.vidgrab.app.core.ui.LoadingBox
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun StatusSaverScreen(onBack: () -> Unit) {
    val vm = koinViewModel<StatusSaverViewModel>()
    val statuses by vm.statuses.collectAsStateWithLifecycle()
    val needsAccess by vm.needsAccess.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var pickerCancelled by remember { mutableStateOf(false) }
    var legacyDenied by remember { mutableStateOf(false) }
    // Android 10 and older read the WhatsApp folder directly and need storage permission first.
    // Explain before asking (UX-013) instead of firing the system prompt on entry.
    var legacyNeedsPermission by remember {
        mutableStateOf(Permissions.legacyRead.isNotEmpty() && !Permissions.granted(context, Permissions.legacyRead))
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) { pickerCancelled = false; vm.onTreeGranted(uri) } else pickerCancelled = true
    }
    val readLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (Permissions.granted(context, Permissions.legacyRead)) {
            legacyNeedsPermission = false
            legacyDenied = false
            vm.refresh()
        } else legacyDenied = true
    }
    LaunchedEffect(Unit) {
        if (!legacyNeedsPermission) vm.refresh()
    }
    // Returning from Settings with the permission allowed: carry on without a restart.
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        if (legacyNeedsPermission && Permissions.granted(context, Permissions.legacyRead)) {
            legacyNeedsPermission = false
            legacyDenied = false
            vm.refresh()
        }
        onPauseOrDispose { }
    }

    Scaffold(topBar = {
        Column {
            QtTopBar("WhatsApp status saver", onBack) { QtIconButton(QtIcons.Refresh, "Refresh", { vm.refresh() }) }
            PrimaryTabRow(selectedTabIndex = tab) {
                Tab(tab == 0, { tab = 0 }, text = { Text("Videos") })
                Tab(tab == 1, { tab = 1 }, text = { Text("Images") })
            }
        }
    }) { pad ->
        val mod = Modifier.fillMaxSize().padding(pad)
        when {
            legacyNeedsPermission -> Column(mod.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(BrandIcons.WhatsApp, null, Modifier.size(64.dp), tint = Color(0xFF25D366))
                Text("Allow access to WhatsApp statuses", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
                Text(
                    if (legacyDenied)
                        "Storage permission is off, so VidGrab can't read the WhatsApp status folder. " +
                            "Allow it in Settings, under Permissions > Storage, then come back."
                    else
                        "On this Android version, VidGrab needs storage permission to read the WhatsApp " +
                            "status folder on your phone. Statuses you save stay on your phone.",
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 16.dp),
                )
                if (legacyDenied) PillButton(
                    "Open Settings", onClick = { Permissions.openAppSettings(context) },
                    modifier = Modifier.fillMaxWidth(), icon = QtIcons.Settings,
                ) else PillButton(
                    "Allow access", onClick = { readLauncher.launch(Permissions.legacyRead) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            needsAccess -> Column(mod.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(BrandIcons.WhatsApp, null, Modifier.size(64.dp), tint = Color(0xFF25D366))
                Text("Allow access to WhatsApp statuses", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
                Text(
                    "VidGrab only reads the WhatsApp status folder you pick — nothing else on your phone.\n\n" +
                        "1. View statuses in WhatsApp first\n2. Tap the button below\n3. Tap “Use this folder”, then “Allow”",
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 16.dp),
                )
                if (pickerCancelled) Text(
                    "Folder access wasn't granted, so statuses can't be shown yet. Tap Grant access and choose “Use this folder”, then “Allow”.",
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(bottom = 16.dp),
                )
                PillButton("Grant access", onClick = {
                    picker.launch(if (Build.VERSION.SDK_INT >= 26) vm.initialTreeUri else null)
                }, modifier = Modifier.fillMaxWidth())
                PillButton(
                    "Open app settings", onClick = { Permissions.openAppSettings(context) },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp), icon = QtIcons.Settings, secondary = true,
                )
                Text("Open WhatsApp", color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp).clickable {
                    context.packageManager.getLaunchIntentForPackage("com.whatsapp")?.let(context::startActivity)
                        ?: Toast.makeText(context, "WhatsApp is not installed", Toast.LENGTH_SHORT).show()
                })
            }
            loading && statuses.isEmpty() -> LoadingBox(mod)
            else -> {
                val list = statuses.filter { it.isVideo == (tab == 0) }
                if (list.isEmpty()) EmptyBox(
                    "No statuses yet", "Open WhatsApp and watch some statuses, then come back", mod, BrandIcons.WhatsApp,
                    actionLabel = "Refresh", onAction = { vm.refresh() }, actionIcon = QtIcons.Refresh,
                )
                else LazyVerticalGrid(GridCells.Fixed(3), mod, contentPadding = PaddingValues(4.dp)) {
                    items(list, key = { it.uri.toString() }) { s ->
                        Box(Modifier.padding(4.dp).aspectRatio(0.75f).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(s.uri, if (s.isVideo) "video/*" else "image/*")
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                }
                            }) {
                            AsyncImage(s.uri, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                            if (s.isVideo) Icon(QtIcons.PlayCircle, null, tint = Color.White, modifier = Modifier.align(Alignment.Center).size(32.dp))
                            IconButton(
                                onClick = { vm.save(s) { ok -> Toast.makeText(context, if (ok) "Saved to downloads" else "Couldn't save", Toast.LENGTH_SHORT).show() } },
                                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).size(40.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primary),
                            ) { Icon(QtIcons.Download, "Save", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(20.dp)) }
                        }
                    }
                }
            }
        }
    }
}
