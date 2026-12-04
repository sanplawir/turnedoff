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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.turnedoff.app.ai.OfflineSynthesizer
import com.turnedoff.app.data.QueueStatus
import com.turnedoff.app.data.QueuedQuery
import com.turnedoff.app.ui.MainUiState
import com.turnedoff.app.ui.components.StatusPill
import com.turnedoff.app.ui.theme.TurnedOffColors

@Composable
fun QueueScreen(
    state: MainUiState,
    onQueueQuestion: (String) -> Unit,
    onFlushQueueNow: () -> Unit,
    onDeleteQueued: (Long) -> Unit,
    onOpenCitation: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    var draftQuery by rememberSaveable { mutableStateOf("") }
    val pendingCount = state.queuedQueries.count { it.status == QueueStatus.PENDING || it.status == QueueStatus.FAILED }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(TurnedOffColors.Canvas),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "queue_header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(TurnedOffColors.Surface)
                    .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Ask Now, Fetch Later",
                    style = MaterialTheme.typography.titleMedium,
                    color = TurnedOffColors.TextPrimary
                )
                Text(
                    text = "Add questions while offline. The moment your phone reconnects, turnedoff fetches fresh coverage, synthesizes an answer, and notifies you.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TurnedOffColors.TextSecondary
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = draftQuery,
                        onValueChange = { draftQuery = it },
                        placeholder = { Text("e.g. Latest SpaceX launch status", color = TurnedOffColors.TextMuted) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TurnedOffColors.Amber,
                            unfocusedBorderColor = TurnedOffColors.Border,
                            focusedContainerColor = TurnedOffColors.Canvas,
                            unfocusedContainerColor = TurnedOffColors.Canvas,
                            focusedTextColor = TurnedOffColors.TextPrimary,
                            unfocusedTextColor = TurnedOffColors.TextPrimary
                        )
                    )
                    Button(
                        enabled = draftQuery.isNotBlank(),
                        onClick = {
                            val q = draftQuery.trim()
                            draftQuery = ""
                            onQueueQuestion(q)
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TurnedOffColors.Amber,
                            contentColor = TurnedOffColors.Canvas
                        )
                    ) {
                        Text("Queue", fontWeight = FontWeight.SemiBold)
                    }
                }

                if (pendingCount > 0) {
                    Button(
                        onClick = onFlushQueueNow,
                        enabled = state.networkStatus.isOnline && !state.isSyncing,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TurnedOffColors.Cyan,
                            contentColor = TurnedOffColors.Canvas
                        )
                    ) {
                        Text(
                            text = if (state.networkStatus.isOnline) "Fetch $pendingCount Queued Answer(s) Now"
                            else "$pendingCount Waiting for Internet Connection",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        if (state.queuedQueries.isEmpty()) {
            item(key = "empty_queue") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No queued questions yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TurnedOffColors.TextMuted
                    )
                }
            }
        } else {
            items(state.queuedQueries, key = { it.id }) { item ->
                QueuedQueryCard(
                    item = item,
                    onDelete = { onDeleteQueued(item.id) },
                    onOpenCitation = onOpenCitation
                )
            }
        }
    }
}

@Composable
private fun QueuedQueryCard(
    item: QueuedQuery,
    onDelete: () -> Unit,
    onOpenCitation: (Long) -> Unit
) {
    val (label, accent, bg) = when (item.status) {
        QueueStatus.PENDING -> Triple("WAITING FOR SYNC", TurnedOffColors.Amber, TurnedOffColors.AmberDim)
        QueueStatus.FETCHING -> Triple("SYNCING", TurnedOffColors.Cyan, TurnedOffColors.CyanDim)
        QueueStatus.COMPLETED -> Triple("ANSWERED OFFLINE", TurnedOffColors.Emerald, TurnedOffColors.EmeraldDim)
        QueueStatus.FAILED -> Triple("RETRY ON NEXT SYNC", TurnedOffColors.Coral, TurnedOffColors.SurfaceElevated)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(TurnedOffColors.Surface)
            .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusPill(label = label, accent = accent, background = bg)
            TextButton(onClick = onDelete, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                Text("Delete", style = MaterialTheme.typography.labelSmall, color = TurnedOffColors.TextMuted)
            }
        }

        Text(
            text = item.query,
            style = MaterialTheme.typography.titleMedium,
            color = TurnedOffColors.TextPrimary
        )

        Text(
            text = "Queued ${OfflineSynthesizer.formatShortDate(item.createdAt)}",
            style = MaterialTheme.typography.labelSmall,
            color = TurnedOffColors.TextMuted
        )

        if (!item.answer.isNullOrBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = item.answer,
                style = MaterialTheme.typography.bodyMedium,
                color = TurnedOffColors.TextSecondary
            )
        }

        if (item.citations.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item.citations.forEach { c ->
                    Text(
                        text = "[${c.index}] ${c.title} (${c.sourceName})",
                        style = MaterialTheme.typography.labelSmall,
                        color = TurnedOffColors.Cyan,
                        modifier = Modifier.clickable { onOpenCitation(c.articleId) }
                    )
                }
            }
        }

        if (!item.errorMessage.isNullOrBlank()) {
            Text(
                text = item.errorMessage,
                style = MaterialTheme.typography.labelSmall,
                color = TurnedOffColors.Coral
            )
        }
    }
}
