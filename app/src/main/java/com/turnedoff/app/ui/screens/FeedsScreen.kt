package com.turnedoff.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnedoff.app.ai.ModelManager
import com.turnedoff.app.ai.OfflineSynthesizer
import com.turnedoff.app.data.Article
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.data.FeedSource
import com.turnedoff.app.ui.MainUiState
import com.turnedoff.app.ui.theme.TurnedOffColors

@Composable
fun FeedsScreen(
    state: MainUiState,
    onSyncNow: () -> Unit,
    onToggleFeed: (Long, Boolean) -> Unit,
    onAddCustomFeed: (name: String, url: String, category: FeedCategory, onResult: (String?) -> Unit) -> Unit,
    onDeleteCustomFeed: (Long) -> Unit,
    onCategoryFilterChange: (FeedCategory?) -> Unit,
    onSearchArticlesChange: (String) -> Unit,
    onOpenArticle: (Article) -> Unit,
    modifier: Modifier = Modifier
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var showFeedsSection by remember { mutableStateOf(true) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(TurnedOffColors.Canvas),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Sync Dashboard Card
        item(key = "sync_dashboard") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(TurnedOffColors.Surface)
                    .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Offline Knowledge Vault",
                            style = MaterialTheme.typography.titleMedium,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = "${state.totalArticleCount} articles · ${ModelManager.formatBytes(state.dbSizeBytes)} · ${OfflineSynthesizer.formatRelativeFreshness(state.settings.lastSyncTimestamp)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                }

                if (state.isSyncing) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = TurnedOffColors.Cyan,
                        trackColor = TurnedOffColors.SurfaceElevated
                    )
                    Text(
                        text = state.syncProgressText.ifBlank { "Syncing..." },
                        style = MaterialTheme.typography.labelSmall,
                        color = TurnedOffColors.Cyan
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onSyncNow,
                        enabled = !state.isSyncing && state.networkStatus.isOnline,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TurnedOffColors.Cyan,
                            contentColor = TurnedOffColors.Canvas
                        )
                    ) {
                        Text(
                            text = if (state.isSyncing) "Syncing..." else if (state.networkStatus.isOnline) "Sync Now" else "Offline",
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    OutlinedButton(
                        onClick = { showAddDialog = true },
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                    ) {
                        Text("+ Add URL / RSS", color = TurnedOffColors.TextPrimary)
                    }
                }
            }
        }

        // Toggle between Sources & Cached Articles
        item(key = "section_toggle") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(TurnedOffColors.Surface)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                SectionTabButton(
                    label = "Sources (${state.feeds.count { it.enabled }}/${state.feeds.size})",
                    selected = showFeedsSection,
                    onClick = { showFeedsSection = true },
                    modifier = Modifier.weight(1f)
                )
                SectionTabButton(
                    label = "Cached Articles (${state.totalArticleCount})",
                    selected = !showFeedsSection,
                    onClick = { showFeedsSection = false },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Category Filter Row
        item(key = "categories") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CategoryChip(
                    label = "All",
                    selected = state.selectedFeedCategory == null,
                    onClick = { onCategoryFilterChange(null) }
                )
                FeedCategory.entries.forEach { cat ->
                    CategoryChip(
                        label = cat.displayName,
                        selected = state.selectedFeedCategory == cat,
                        onClick = { onCategoryFilterChange(cat) }
                    )
                }
            }
        }

        if (showFeedsSection) {
            val visibleFeeds = if (state.selectedFeedCategory == null) state.feeds
            else state.feeds.filter { it.category == state.selectedFeedCategory }

            items(visibleFeeds, key = { "feed_${it.id}" }) { feed ->
                FeedSourceRow(
                    feed = feed,
                    onToggle = { onToggleFeed(feed.id, it) },
                    onDelete = if (feed.isCustom) ({ onDeleteCustomFeed(feed.id) }) else null
                )
            }
        } else {
            item(key = "offline_search_bar") {
                OutlinedTextField(
                    value = state.articleSearchQuery,
                    onValueChange = onSearchArticlesChange,
                    placeholder = {
                        Text("Search cached articles offline...", color = TurnedOffColors.TextMuted)
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TurnedOffColors.Cyan,
                        unfocusedBorderColor = TurnedOffColors.Border,
                        focusedContainerColor = TurnedOffColors.Surface,
                        unfocusedContainerColor = TurnedOffColors.Surface,
                        focusedTextColor = TurnedOffColors.TextPrimary,
                        unfocusedTextColor = TurnedOffColors.TextPrimary
                    )
                )
            }

            if (state.articles.isEmpty()) {
                item(key = "empty_articles") {
                    Text(
                        text = if (state.totalArticleCount == 0) {
                            "No cached articles yet. Tap Sync Now while online to build your offline news vault."
                        } else {
                            "No cached articles match your current filter."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = TurnedOffColors.TextSecondary,
                        modifier = Modifier.padding(vertical = 24.dp)
                    )
                }
            } else {
                items(state.articles, key = { "article_${it.id}" }) { article ->
                    ArticlePreviewCard(article = article, onClick = { onOpenArticle(article) })
                }
            }
        }
    }

    if (showAddDialog) {
        AddCustomFeedDialog(
            onDismiss = { showAddDialog = false },
            onAdd = { name, url, category, onErr ->
                onAddCustomFeed(name, url, category) { err ->
                    if (err == null) showAddDialog = false else onErr(err)
                }
            }
        )
    }
}

@Composable
private fun SectionTabButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) TurnedOffColors.SurfaceElevated else TurnedOffColors.Surface)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) TurnedOffColors.Cyan else TurnedOffColors.TextSecondary
        )
    }
}

@Composable
private fun CategoryChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) TurnedOffColors.CyanDim else TurnedOffColors.Surface)
            .border(
                1.dp,
                if (selected) TurnedOffColors.Cyan else TurnedOffColors.Border,
                RoundedCornerShape(50)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) TurnedOffColors.Cyan else TurnedOffColors.TextSecondary
        )
    }
}

@Composable
private fun FeedSourceRow(
    feed: FeedSource,
    onToggle: (Boolean) -> Unit,
    onDelete: (() -> Unit)?
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(TurnedOffColors.Surface)
            .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = feed.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = TurnedOffColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = feed.category.displayName,
                    style = MaterialTheme.typography.labelSmall,
                    color = TurnedOffColors.Emerald
                )
            }
            Text(
                text = feed.url,
                style = MaterialTheme.typography.labelSmall,
                color = TurnedOffColors.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!feed.lastError.isNullOrBlank()) {
                Text(
                    text = "Last sync note: ${feed.lastError}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TurnedOffColors.Amber,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        if (onDelete != null) {
            TextButton(onClick = onDelete) {
                Text("Remove", color = TurnedOffColors.Coral, style = MaterialTheme.typography.labelSmall)
            }
        }
        Switch(
            checked = feed.enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = TurnedOffColors.Canvas,
                checkedTrackColor = TurnedOffColors.Cyan,
                uncheckedTrackColor = TurnedOffColors.SurfaceElevated
            )
        )
    }
}

@Composable
private fun ArticlePreviewCard(article: Article, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(TurnedOffColors.Surface)
            .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${article.sourceName} · ${article.category.displayName}",
                style = MaterialTheme.typography.labelSmall,
                color = TurnedOffColors.Cyan
            )
            Text(
                text = OfflineSynthesizer.formatShortDate(article.publishedAt),
                style = MaterialTheme.typography.labelSmall,
                color = TurnedOffColors.TextMuted
            )
        }
        Text(
            text = article.title,
            style = MaterialTheme.typography.titleMedium,
            color = TurnedOffColors.TextPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = article.summary,
            style = MaterialTheme.typography.bodyMedium,
            color = TurnedOffColors.TextSecondary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AddCustomFeedDialog(
    onDismiss: () -> Unit,
    onAdd: (name: String, url: String, category: FeedCategory, onError: (String) -> Unit) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var selectedCat by remember { mutableStateOf(FeedCategory.CUSTOM) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var submitting by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        containerColor = TurnedOffColors.Surface,
        titleContentColor = TurnedOffColors.TextPrimary,
        textContentColor = TurnedOffColors.TextSecondary,
        title = { Text("Add RSS Feed or Webpage") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Paste an HTTPS RSS/Atom feed or any webpage URL. turnedoff auto-discovers RSS feeds or saves the webpage straight into your Offline Knowledge Vault.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TurnedOffColors.TextSecondary
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; errorText = null },
                    label = { Text("HTTPS Feed or Webpage URL") },
                    placeholder = { Text("https://example.com/rss or article link", color = TurnedOffColors.TextMuted) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name (Optional — auto-detected)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FeedCategory.entries.forEach { cat ->
                        CategoryChip(
                            label = cat.displayName,
                            selected = selectedCat == cat,
                            onClick = { selectedCat = cat }
                        )
                    }
                }
                if (errorText != null) {
                    Text(
                        text = errorText!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = TurnedOffColors.Coral
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !submitting && url.trim().isNotBlank(),
                onClick = {
                    submitting = true
                    errorText = null
                    onAdd(name.trim(), url.trim(), selectedCat) { err ->
                        submitting = false
                        errorText = err
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = TurnedOffColors.Cyan,
                    contentColor = TurnedOffColors.Canvas
                )
            ) {
                Text(if (submitting) "Saving..." else "Add to Vault")
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss) {
                Text("Cancel", color = TurnedOffColors.TextSecondary)
            }
        }
    )
}
