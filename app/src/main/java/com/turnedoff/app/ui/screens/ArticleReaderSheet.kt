package com.turnedoff.app.ui.screens

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.turnedoff.app.ai.OfflineSynthesizer
import com.turnedoff.app.data.Article
import com.turnedoff.app.security.UrlSecurityValidator
import com.turnedoff.app.ui.components.StatusPill
import com.turnedoff.app.ui.theme.TurnedOffColors

@Composable
fun ArticleReaderDialog(
    article: Article,
    isOnline: Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(TurnedOffColors.Canvas)
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(TurnedOffColors.Surface)
                    .border(1.dp, TurnedOffColors.Border)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusPill(
                    label = "OFFLINE READER",
                    accent = TurnedOffColors.Emerald,
                    background = TurnedOffColors.EmeraldDim
                )
                TextButton(onClick = onDismiss) {
                    Text("Close", color = TurnedOffColors.Cyan)
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "${article.sourceName} · ${article.category.displayName}",
                    style = MaterialTheme.typography.labelMedium,
                    color = TurnedOffColors.Cyan
                )
                Text(
                    text = article.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = TurnedOffColors.TextPrimary
                )
                Text(
                    text = "Published ${OfflineSynthesizer.formatShortDate(article.publishedAt)} · Cached ${OfflineSynthesizer.formatShortDate(article.syncedAt)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TurnedOffColors.TextMuted
                )

                Spacer(Modifier.height(4.dp))

                Text(
                    text = article.content.ifBlank { article.summary },
                    style = MaterialTheme.typography.bodyLarge,
                    color = TurnedOffColors.TextPrimary
                )

                val validUrl = UrlSecurityValidator.validateHttpsUrl(article.url)
                if (validUrl.isValid && validUrl.normalizedUrl != null) {
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, validUrl.normalizedUrl.toUri()))
                            }
                        },
                        enabled = isOnline,
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                    ) {
                        Text(
                            text = if (isOnline) "Open Original Article in Browser" else "Original Link (Requires Internet)",
                            color = if (isOnline) TurnedOffColors.Cyan else TurnedOffColors.TextMuted
                        )
                    }
                }
            }
        }
    }
}
