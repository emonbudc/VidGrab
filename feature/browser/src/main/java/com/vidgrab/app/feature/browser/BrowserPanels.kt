package com.vidgrab.app.feature.browser

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vidgrab.app.core.designsystem.PillButton
import com.vidgrab.app.core.designsystem.QtIconButton
import com.vidgrab.app.core.designsystem.icon.QtIcons
import kotlinx.coroutines.launch

/** Brave-style Shields panel for the current site. English UI, like the rest of VidGrab. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShieldsSheet(
    host: String?,
    blockedOnPage: Int,
    onDismiss: () -> Unit,
    onSettingsChanged: () -> Unit,
    onReload: () -> Unit = {},
) {
    val settings by Shields.settings.collectAsStateWithLifecycle()
    val downHere = Shields.isDownFor(host)
    val active = settings.enabled && !downHere
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 28.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    QtIcons.Shield, null, Modifier.size(28.dp),
                    tint = if (active) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text("Shields", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        when {
                            !settings.enabled -> "Shields are off"
                            downHere -> "Shields down for ${host ?: "this site"}"
                            else -> "Shields up for ${host ?: "this site"}"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.enabled,
                    onCheckedChange = { v ->
                        Shields.update { it.copy(enabled = v) }
                        onSettingsChanged()
                    },
                )
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ShieldStat("$blockedOnPage", "Blocked on this page")
                ShieldStat("${settings.totalBlocked}", "Blocked in total")
            }
            Spacer(Modifier.height(8.dp))
            if (host != null) {
                ShieldToggle(
                    "Shields for this site", "Turn off only for $host if the page breaks",
                    checked = !downHere,
                ) { v ->
                    Shields.setDownForHost(host, down = !v)
                    onSettingsChanged()
                }
            }
            ShieldToggle(
                "Block ads & trackers", "Stops ad requests and hides ad boxes on the page",
                checked = settings.blockAdsTrackers,
            ) { v -> Shields.update { it.copy(blockAdsTrackers = v) }; onSettingsChanged() }
            ShieldToggle(
                "Upgrade to HTTPS", "Opens http:// pages over https:// when possible",
                checked = settings.httpsUpgrade,
            ) { v -> Shields.update { it.copy(httpsUpgrade = v) }; onSettingsChanged() }
            ShieldToggle(
                "Fingerprint protection", "Adds per-session noise to canvas/WebGL fingerprints",
                checked = settings.fingerprintProtection,
            ) { v -> Shields.update { it.copy(fingerprintProtection = v) }; onSettingsChanged() }
            ShieldToggle(
                "Block cross-site cookies", "Sites cannot set cookies for other sites",
                checked = settings.blockThirdPartyCookies,
            ) { v -> Shields.update { it.copy(blockThirdPartyCookies = v) }; onSettingsChanged() }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Settings apply after the page reloads.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                PillButton("Reload page", { onDismiss(); onReload() }, icon = QtIcons.Refresh, secondary = true)
            }
        }
    }
}

@Composable
private fun ShieldStat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 8.dp)) {
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(
            label, style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ShieldToggle(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable { onChange(!checked) }
            .semantics { contentDescription = "$title, ${if (checked) "on" else "off"}" }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Extensions manager: install from file / URL / Chrome Web Store link, enable, remove. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtensionsSheet(onDismiss: () -> Unit, onReload: () -> Unit = {}, onOpenStore: () -> Unit = {}) {
    val context = LocalContext.current
    val extensions by Extensions.list.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }

    fun report(result: Result<BrowserExtension>) {
        busy = false
        messageIsError = result.isFailure
        message = result.fold(
            onSuccess = { "Installed ${it.name}${if (it.version.isNotBlank()) " ${it.version}" else ""}." },
            onFailure = { it.message ?: "Install failed" },
        )
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true; message = null
        scope.launch {
            val result = runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Could not read that file")
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "extension.zip"
                Extensions.installBytes(bytes, name, "File").getOrThrow()
            }
            report(result)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 28.dp),
        ) {
            Text("Extensions", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "All extensions are allowed. Install a .zip/.xpi/.crx package or a .user.js " +
                    "userscript from a file or a link, including Chrome Web Store links. " +
                    "Content scripts run on matching pages; background workers and popups " +
                    "cannot run inside the app browser.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = url, onValueChange = { url = it },
                label = { Text("Extension link") },
                placeholder = { Text("Chrome Web Store link or direct .zip/.crx/.user.js URL") },
                singleLine = true, enabled = !busy,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = {
                    if (!busy && url.isNotBlank()) {
                        busy = true; message = null
                        scope.launch { report(Extensions.installFromUrl(url)) }
                    }
                }),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Install from link", {
                    busy = true; message = null
                    scope.launch { report(Extensions.installFromUrl(url)) }
                }, icon = QtIcons.Download, enabled = !busy && url.isNotBlank())
                PillButton("Chrome Web Store", { onOpenStore() },
                    icon = QtIcons.Public, secondary = true, enabled = !busy)
                PillButton("Install from file", {
                    picker.launch(arrayOf("*/*"))
                }, icon = QtIcons.Folder, secondary = true, enabled = !busy)
                if (busy) CircularProgressIndicator(Modifier.size(22.dp).padding(top = 10.dp))
            }
            message?.let {
                Row(
                    Modifier.padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        it, style = MaterialTheme.typography.bodyMedium,
                        color = if (messageIsError) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    if (!messageIsError) {
                        PillButton("Reload page", { onDismiss(); onReload() },
                            icon = QtIcons.Refresh, secondary = true)
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            if (extensions.isEmpty()) {
                Text(
                    "No extensions installed yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    "Installed (${extensions.size})",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                extensions.forEach { ext ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(QtIcons.Tune, null, Modifier.size(26.dp),
                            tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(
                                ext.name + if (ext.version.isNotBlank()) "  ${ext.version}" else "",
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                listOfNotNull(
                                    ext.source,
                                    ext.description.takeIf { it.isNotBlank() },
                                    "background running".takeIf { ext.hasBackground && ext.enabled },
                                    ext.permissions.takeIf { it.isNotEmpty() }
                                        ?.joinToString(", ", prefix = "Permissions: "),
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Switch(
                            checked = ext.enabled,
                            onCheckedChange = { Extensions.setEnabled(ext.id, it) },
                        )
                        QtIconButton(QtIcons.Delete, "Remove ${ext.name}", { Extensions.remove(ext.id) })
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    }
}
