package com.turnedoff.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.turnedoff.app.ai.ModelManager
import com.turnedoff.app.data.InstalledModel
import com.turnedoff.app.data.ModelCatalogItem
import com.turnedoff.app.ui.MainUiState
import com.turnedoff.app.ui.components.StatusPill
import com.turnedoff.app.ui.theme.TurnedOffColors

@Composable
fun ModelsSettingsScreen(
    state: MainUiState,
    onDownloadModel: (ModelCatalogItem) -> Unit,
    onCancelDownload: () -> Unit,
    onImportLocalModelClick: () -> Unit,
    onRescanModels: () -> Unit,
    onScanFolderClick: () -> Unit,
    onSelectModel: (InstalledModel?) -> Unit,
    onDeleteModel: (InstalledModel) -> Unit,
    onWifiOnlyChanged: (Boolean) -> Unit,
    onSyncIntervalChanged: (Int) -> Unit,
    onRetentionDaysChanged: (Int) -> Unit,
    onCheckForUpdates: () -> Unit,
    onClearChat: () -> Unit,
    onClearArticles: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(TurnedOffColors.Canvas),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Active AI Engine Card
        item(key = "active_engine") {
            SectionCard(title = "On-Device AI Engine") {
                val usingInstant = state.settings.activeModelPath.isNullOrBlank()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (usingInstant) "Instant Offline RAG Engine" else state.settings.activeModelName ?: "Local LLM",
                            style = MaterialTheme.typography.titleMedium,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = if (usingInstant) {
                                "Math, clock, synced news & online auto-learning active. Download Qwen 2.5 below to unlock JARVIS's full independent offline thinking across every topic."
                            } else {
                                "JARVIS full offline reasoning active via Google MediaPipe GenAI (100% local)."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                    StatusPill(
                        label = "LOCAL",
                        accent = TurnedOffColors.Emerald,
                        background = TurnedOffColors.EmeraldDim
                    )
                }

                if (!usingInstant) {
                    OutlinedButton(
                        onClick = { onSelectModel(null) },
                        shape = RoundedCornerShape(10.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                    ) {
                        Text("Switch to Instant RAG Engine (Zero RAM)", color = TurnedOffColors.TextPrimary)
                    }
                }

                if (state.activeDownloadId != null) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { state.downloadProgress },
                        modifier = Modifier.fillMaxWidth(),
                        color = TurnedOffColors.Cyan,
                        trackColor = TurnedOffColors.SurfaceElevated
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = state.downloadStatusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.Cyan,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onCancelDownload) {
                            Text("Cancel", color = TurnedOffColors.Coral)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onRescanModels,
                        enabled = !state.isScanningModels && state.activeDownloadId == null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Emerald.copy(alpha = 0.6f))
                    ) {
                        Text(
                            if (state.isScanningModels) "Scanning..." else "Auto-Detect Models",
                            color = TurnedOffColors.Emerald,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    OutlinedButton(
                        onClick = onScanFolderClick,
                        enabled = state.activeDownloadId == null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Cyan.copy(alpha = 0.5f))
                    ) {
                        Text(
                            "Scan Folder",
                            color = TurnedOffColors.Cyan,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }

                OutlinedButton(
                    onClick = onImportLocalModelClick,
                    enabled = state.activeDownloadId == null,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                ) {
                    Text("Import Single .task / .bin Model File", color = TurnedOffColors.TextPrimary)
                }
            }
        }

        // Installed & Auto-Detected Models
        if (state.installedModels.isNotEmpty()) {
            item(key = "installed_header") {
                Text(
                    text = "DETECTED & INSTALLED MODELS (${ModelManager.formatBytes(state.modelsSizeBytes)})",
                    style = MaterialTheme.typography.labelSmall,
                    color = TurnedOffColors.TextMuted
                )
            }
            items(state.installedModels, key = { it.filePath + "|" + (it.contentUri ?: "") }) { model ->
                val isActive = state.settings.activeModelPath == model.filePath && model.contentUri == null
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(TurnedOffColors.Surface)
                        .border(
                            1.dp,
                            if (isActive) TurnedOffColors.Emerald else TurnedOffColors.Border,
                            RoundedCornerShape(14.dp)
                        )
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(model.name, style = MaterialTheme.typography.titleMedium, color = TurnedOffColors.TextPrimary)
                        Text(
                            text = "${ModelManager.formatBytes(model.sizeBytes)} · ${model.sourceLabel} · ${if (isActive) "Active" else "Ready"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isActive) TurnedOffColors.Emerald else TurnedOffColors.TextSecondary
                        )
                    }
                    if (!isActive) {
                        TextButton(onClick = { onSelectModel(model) }) {
                            Text(
                                if (model.contentUri != null) "Activate" else "Use",
                                color = TurnedOffColors.Cyan
                            )
                        }
                    }
                    if (model.isManaged) {
                        TextButton(onClick = { onDeleteModel(model) }) {
                            Text("Delete", color = TurnedOffColors.Coral)
                        }
                    } else {
                        StatusPill(
                            label = "DETECTED",
                            accent = TurnedOffColors.Cyan,
                            background = TurnedOffColors.CyanDim
                        )
                    }
                }
            }
        }

        // Optional Open-Weight Model Catalog
        item(key = "catalog_header") {
            Text(
                text = "OPTIONAL ON-DEVICE LLM MODELS (DOWNLOAD OVER WI-FI)",
                style = MaterialTheme.typography.labelSmall,
                color = TurnedOffColors.TextMuted
            )
        }
        items(state.catalogModels, key = { it.id }) { item ->
            val alreadyInstalled = state.installedModels.any { ModelManager.matchesCatalogItem(it, item) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(TurnedOffColors.Surface)
                    .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(14.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(item.name, style = MaterialTheme.typography.titleMedium, color = TurnedOffColors.TextPrimary)
                    Text("${item.sizeLabel} · ${item.ramRequired}", style = MaterialTheme.typography.labelSmall, color = TurnedOffColors.Cyan)
                }
                Text(item.description, style = MaterialTheme.typography.bodyMedium, color = TurnedOffColors.TextSecondary)
                if (!alreadyInstalled) {
                    Button(
                        onClick = { onDownloadModel(item) },
                        enabled = state.activeDownloadId == null && state.networkStatus.isOnline,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TurnedOffColors.Cyan,
                            contentColor = TurnedOffColors.Canvas
                        )
                    ) {
                        Text(
                            if (state.networkStatus.isOnline) "Download ${item.tier} Model" else "Connect to Wi-Fi to Download",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                } else {
                    Text("Detected on device · Ready to use", style = MaterialTheme.typography.labelSmall, color = TurnedOffColors.Emerald)
                }
            }
        }

        // Sync & Storage Settings
        item(key = "sync_settings") {
            SectionCard(title = "Sync & Storage Controls") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Wi-Fi-Only Sync", style = MaterialTheme.typography.bodyLarge, color = TurnedOffColors.TextPrimary)
                        Text("Avoid mobile data when syncing articles", style = MaterialTheme.typography.labelSmall, color = TurnedOffColors.TextSecondary)
                    }
                    Switch(
                        checked = state.settings.wifiOnlySync,
                        onCheckedChange = onWifiOnlyChanged,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = TurnedOffColors.Canvas,
                            checkedTrackColor = TurnedOffColors.Cyan
                        )
                    )
                }

                Text("Auto-Sync Frequency", style = MaterialTheme.typography.labelMedium, color = TurnedOffColors.TextSecondary)
                OptionRow(
                    options = listOf(2 to "2h", 6 to "6h", 12 to "12h", 24 to "24h", 0 to "Manual"),
                    selected = state.settings.autoSyncIntervalHours,
                    onSelect = onSyncIntervalChanged
                )

                Text("Auto-Expire Cached Articles After", style = MaterialTheme.typography.labelMedium, color = TurnedOffColors.TextSecondary)
                OptionRow(
                    options = listOf(7 to "7 days", 14 to "14 days", 30 to "30 days"),
                    selected = state.settings.retentionDays,
                    onSelect = onRetentionDaysChanged
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = onClearChat,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                    ) {
                        Text("Clear Chat", color = TurnedOffColors.TextPrimary)
                    }
                    OutlinedButton(
                        onClick = onClearArticles,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Coral.copy(alpha = 0.5f))
                    ) {
                        Text("Clear Articles", color = TurnedOffColors.Coral)
                    }
                }
            }
        }

        // App Updates Card
        item(key = "app_updates_card") {
            SectionCard(title = "App Updates") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "turnedoff v${com.turnedoff.app.BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.bodyLarge,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = "Checks HTTPS release manifest when online and notifies you of new versions.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                }
                OutlinedButton(
                    onClick = onCheckForUpdates,
                    enabled = !state.isCheckingUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Cyan.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = if (state.isCheckingUpdate) "Checking for Updates..." else "Check for Updates",
                        color = TurnedOffColors.Cyan
                    )
                }
            }
        }

        // Privacy & Security Guarantee
        item(key = "privacy_card") {
            SectionCard(title = "Privacy & Security") {
                Text(
                    text = "• 100% private on-device chat & knowledge database\n" +
                        "• Strict HTTPS-only sync (cleartext HTTP & private network SSRF blocked)\n" +
                        "• Cloud backup disabled for chats and local database\n" +
                        "• Zero analytics, zero ads, zero third-party AI telemetry",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TurnedOffColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(TurnedOffColors.Surface)
            .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(text = title, style = MaterialTheme.typography.titleMedium, color = TurnedOffColors.TextPrimary)
        content()
    }
}

@Composable
private fun OptionRow(
    options: List<Pair<Int, String>>,
    selected: Int,
    onSelect: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        options.forEach { (value, label) ->
            val isSel = selected == value
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isSel) TurnedOffColors.CyanDim else TurnedOffColors.Canvas)
                    .border(
                        1.dp,
                        if (isSel) TurnedOffColors.Cyan else TurnedOffColors.Border,
                        RoundedCornerShape(10.dp)
                    )
                    .clickable { onSelect(value) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isSel) TurnedOffColors.Cyan else TurnedOffColors.TextSecondary
                )
            }
        }
    }
}
