package com.turnedoff.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnedoff.app.ai.OfflineSynthesizer
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.Citation
import com.turnedoff.app.data.MessageRole
import com.turnedoff.app.ui.MainUiState
import com.turnedoff.app.ui.components.JarvisRobotOrbCompose
import com.turnedoff.app.ui.components.MicIcon
import com.turnedoff.app.ui.components.SendArrowIcon
import com.turnedoff.app.ui.components.TurnedOffLogoMark
import com.turnedoff.app.ui.theme.TurnedOffColors
import com.turnedoff.app.voice.AudioInputOwner
import com.turnedoff.app.voice.AudioInputStatus
import com.turnedoff.app.voice.JarvisLog
import com.turnedoff.app.voice.JarvisMemoryMode
import com.turnedoff.app.voice.JarvisMode

private val suggestedPrompts = listOf(
    "What is 1 + 1?",
    "Explain black holes simply",
    "Summarize today's news",
    "What's the latest in Tech?",
    "Hello Jarvis"
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AskScreen(
    state: MainUiState,
    hasMicPermission: Boolean,
    onSendQuestion: (String) -> Unit,
    onOpenCitation: (Long) -> Unit,
    onQueueQuestion: (String) -> Unit,
    onSyncNow: () -> Unit,
    onVoiceButtonClick: () -> Unit,
    onFinishDictation: () -> Unit,
    onStopVoice: () -> Unit,
    modifier: Modifier = Modifier
) {
    var inputText by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(state.messages.size, state.isThinking) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(TurnedOffColors.Canvas)
            .imePadding()
    ) {
        // Freshness & Engine sub-bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(TurnedOffColors.Surface)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${state.totalArticleCount} offline articles · ${OfflineSynthesizer.formatRelativeFreshness(state.settings.lastSyncTimestamp)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = TurnedOffColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val memoryLabel = when (state.jarvisVoiceState.activeMemoryMode) {
                    JarvisMemoryMode.DEVICE_CONTROL -> "Device Control Mode"
                    JarvisMemoryMode.QA_CONVERSATION -> "Q&A Mode"
                }
                Text(
                    text = "JARVIS Engine: ${state.settings.activeModelName ?: "Instant RAG + Auto-Learn"} · $memoryLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.jarvisVoiceState.activeMemoryMode == JarvisMemoryMode.DEVICE_CONTROL) {
                        TurnedOffColors.Emerald
                    } else {
                        TurnedOffColors.Cyan
                    }
                )
            }
            if (state.networkStatus.isOnline && !state.isSyncing) {
                OutlinedButton(
                    onClick = onSyncNow,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(50),
                    border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Cyan.copy(alpha = 0.5f))
                ) {
                    Text("Sync", style = MaterialTheme.typography.labelMedium, color = TurnedOffColors.Cyan)
                }
            }
        }

        // Live In-App JARVIS Robot Orb + Speaking/Dictation/Error Subtitle Bar
        val voice = state.jarvisVoiceState
        val audioSnap = state.audioInputSnapshot
        val isConversationMicActive = audioSnap.owner == AudioInputOwner.CONVERSATION_MIC &&
            audioSnap.status == AudioInputStatus.LISTENING
        val isAudioError = audioSnap.status == AudioInputStatus.ERROR && !audioSnap.errorMessage.isNullOrBlank()

        LaunchedEffect(
            hasMicPermission,
            audioSnap.owner,
            audioSnap.status,
            audioSnap.errorMessage,
            voice.mode,
            voice.isBackgroundRunning,
            state.isThinking,
            state.isNeuralVoicePackInstalled,
            state.isOfflineVoicePackInstalled,
            state.isDownloadingVoicePack
        ) {
            JarvisLog.d(
                "ASK_MIC_UI",
                "state enabled=true clickable=true alpha=1.0 visible=true " +
                    "hasMicPerm=$hasMicPermission convMicActive=$isConversationMicActive " +
                    "audioOwner=${audioSnap.owner} audioStatus=${audioSnap.status} " +
                    "voiceMode=${voice.mode} bgRunning=${voice.isBackgroundRunning} " +
                    "isThinking=${state.isThinking} neuralReady=${state.isNeuralVoicePackInstalled} " +
                    "voskReady=${state.isOfflineVoicePackInstalled} downloadingVoice=${state.isDownloadingVoicePack} " +
                    "audioErr=${audioSnap.errorMessage}"
            )
        }

        val showVoiceRibbon = isConversationMicActive ||
            voice.mode == JarvisMode.SPEAKING ||
            voice.mode == JarvisMode.THINKING ||
            isAudioError ||
            (voice.mode == JarvisMode.IDLE && voice.liveSubtitle.isNotBlank())
        if (showVoiceRibbon) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(TurnedOffColors.SurfaceElevated)
                    .border(
                        1.dp,
                        when {
                            isAudioError -> TurnedOffColors.Coral
                            voice.mode == JarvisMode.SPEAKING -> TurnedOffColors.Emerald
                            else -> TurnedOffColors.Cyan
                        },
                        RoundedCornerShape(16.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                JarvisRobotOrbCompose(
                    mode = if (isConversationMicActive) JarvisMode.COMMAND_LISTENING else voice.mode,
                    size = 48.dp
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            isAudioError -> "MICROPHONE ERROR"
                            voice.mode == JarvisMode.SPEAKING -> "JARVIS SPEAKING"
                            isConversationMicActive -> if (state.isNeuralVoicePackInstalled) {
                                "JARVIS LISTENING (NEURAL OFFLINE)"
                            } else {
                                "JARVIS LISTENING (OFFLINE)"
                            }
                            voice.mode == JarvisMode.THINKING -> "JARVIS THINKING"
                            else -> "JARVIS VOICE"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            isAudioError -> TurnedOffColors.Coral
                            voice.mode == JarvisMode.SPEAKING -> TurnedOffColors.Emerald
                            else -> TurnedOffColors.Cyan
                        }
                    )
                    Text(
                        text = if (isAudioError) {
                            audioSnap.errorMessage ?: "Microphone error."
                        } else {
                            voice.liveSubtitle.ifBlank { "Processing..." }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = TurnedOffColors.TextPrimary,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (isConversationMicActive) {
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { voice.micLevel.coerceIn(0.05f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = TurnedOffColors.Emerald,
                            trackColor = TurnedOffColors.Canvas
                        )
                    }
                }
                if (isConversationMicActive) {
                    Button(
                        onClick = onFinishDictation,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TurnedOffColors.Emerald,
                            contentColor = TurnedOffColors.Canvas
                        )
                    ) {
                        Text("Send", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                    }
                }
                OutlinedButton(
                    onClick = onStopVoice,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(50),
                    border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Coral.copy(alpha = 0.7f))
                ) {
                    Text(
                        text = if (isAudioError || (!isConversationMicActive && voice.mode == JarvisMode.IDLE)) "Dismiss" else "Stop",
                        style = MaterialTheme.typography.labelSmall,
                        color = TurnedOffColors.Coral
                    )
                }
            }
        }

        if (state.messages.isEmpty()) {
            EmptyAskState(
                totalArticles = state.totalArticleCount,
                isOnline = state.networkStatus.isOnline,
                isSyncing = state.isSyncing,
                onPromptClick = { onSendQuestion(it) },
                onSyncNow = onSyncNow,
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(state.messages, key = { it.id }) { msg ->
                    val alreadyQueued = !msg.queuedQuery.isNullOrBlank() && state.queuedQueries.any {
                        it.query.equals(msg.queuedQuery, ignoreCase = true)
                    }
                    ChatBubble(
                        message = msg,
                        alreadyQueued = alreadyQueued,
                        onOpenCitation = onOpenCitation,
                        onQueueQuestion = onQueueQuestion
                    )
                }
                if (state.isThinking) {
                    item(key = "thinking") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = TurnedOffColors.Emerald
                            )
                            Text(
                                text = "JARVIS is thinking...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TurnedOffColors.TextSecondary
                            )
                        }
                    }
                }
            }
        }

        // Input Composer
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(TurnedOffColors.Surface)
                .border(1.dp, TurnedOffColors.Border)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Always tappable 48dp mic button bound strictly to CONVERSATION_MIC ownership (never global popup mode)
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(
                        if (isConversationMicActive) TurnedOffColors.EmeraldDim
                        else TurnedOffColors.SurfaceElevated
                    )
                    .border(
                        1.dp,
                        when {
                            isConversationMicActive -> TurnedOffColors.Emerald
                            isAudioError -> TurnedOffColors.Coral
                            else -> TurnedOffColors.Cyan.copy(alpha = 0.55f)
                        },
                        CircleShape
                    )
                    .clickable(enabled = true) {
                        JarvisLog.d(
                            "ASK_MIC_UI",
                            "Ask mic tapped convMicActive=$isConversationMicActive hasMicPerm=$hasMicPermission " +
                                "audioOwner=${audioSnap.owner} audioStatus=${audioSnap.status} isThinking=${state.isThinking}"
                        )
                        if (isConversationMicActive) {
                            onFinishDictation()
                        } else {
                            onVoiceButtonClick()
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                MicIcon(
                    tint = when {
                        isConversationMicActive -> TurnedOffColors.Emerald
                        isAudioError -> TurnedOffColors.Coral
                        else -> TurnedOffColors.Cyan
                    },
                    modifier = Modifier.size(22.dp)
                )
            }

            OutlinedTextField(
                value = inputText,
                onValueChange = { inputText = it },
                placeholder = {
                    Text(
                        text = "Ask a question or give a command...",
                        color = TurnedOffColors.TextMuted,
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                modifier = Modifier.weight(1f),
                maxLines = 4,
                shape = RoundedCornerShape(22.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = TurnedOffColors.Cyan,
                    unfocusedBorderColor = TurnedOffColors.Border,
                    focusedContainerColor = TurnedOffColors.Canvas,
                    unfocusedContainerColor = TurnedOffColors.Canvas,
                    focusedTextColor = TurnedOffColors.TextPrimary,
                    unfocusedTextColor = TurnedOffColors.TextPrimary,
                    cursorColor = TurnedOffColors.Cyan
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    if (inputText.isNotBlank() && !state.isThinking) {
                        val q = inputText
                        inputText = ""
                        onSendQuestion(q)
                    }
                })
            )

            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(
                        if (inputText.isNotBlank() && !state.isThinking) TurnedOffColors.Cyan
                        else TurnedOffColors.SurfaceElevated
                    )
                    .clickable(enabled = inputText.isNotBlank() && !state.isThinking) {
                        val q = inputText
                        inputText = ""
                        onSendQuestion(q)
                    },
                contentAlignment = Alignment.Center
            ) {
                SendArrowIcon(
                    tint = if (inputText.isNotBlank() && !state.isThinking) TurnedOffColors.Canvas else TurnedOffColors.TextMuted,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmptyAskState(
    totalArticles: Int,
    isOnline: Boolean,
    isSyncing: Boolean,
    onPromptClick: (String) -> Unit,
    onSyncNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        TurnedOffLogoMark(size = 72.dp)
        Spacer(Modifier.height(16.dp))
        Text(
            text = "JARVIS · turnedoff",
            style = MaterialTheme.typography.titleLarge,
            color = TurnedOffColors.TextPrimary
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Ask any question—online or offline.\nSay \"Jarvis Assemble\" or tap the mic anytime.",
            style = MaterialTheme.typography.bodyMedium,
            color = TurnedOffColors.TextSecondary,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )

        Spacer(Modifier.height(20.dp))

        if (totalArticles == 0) {
            Button(
                onClick = onSyncNow,
                enabled = isOnline && !isSyncing,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TurnedOffColors.Cyan,
                    contentColor = TurnedOffColors.Canvas
                )
            ) {
                Text(
                    text = if (isSyncing) "Syncing Feeds..." else if (isOnline) "Sync Recent News Now" else "Connect to Wi-Fi for First Sync",
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(20.dp))
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            suggestedPrompts.forEach { prompt ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(TurnedOffColors.Surface)
                        .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(50))
                        .clickable { onPromptClick(prompt) }
                        .padding(horizontal = 14.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = prompt,
                        style = MaterialTheme.typography.labelMedium,
                        color = TurnedOffColors.TextPrimary
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatBubble(
    message: ChatMessage,
    alreadyQueued: Boolean,
    onOpenCitation: (Long) -> Unit,
    onQueueQuestion: (String) -> Unit
) {
    val isUser = message.role == MessageRole.USER
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(if (isUser) 0.84f else 0.96f)
                .clip(
                    RoundedCornerShape(
                        topStart = 18.dp,
                        topEnd = 18.dp,
                        bottomStart = if (isUser) 18.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 18.dp
                    )
                )
                .background(if (isUser) TurnedOffColors.CyanDim else TurnedOffColors.Surface)
                .border(
                    1.dp,
                    if (isUser) TurnedOffColors.Cyan.copy(alpha = 0.4f) else TurnedOffColors.Border,
                    RoundedCornerShape(
                        topStart = 18.dp,
                        topEnd = 18.dp,
                        bottomStart = if (isUser) 18.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 18.dp
                    )
                )
                .padding(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isUser && message.engineUsed.isNotBlank()) {
                    Text(
                        text = message.engineUsed.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = TurnedOffColors.Emerald
                    )
                }

                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyLarge,
                    color = TurnedOffColors.TextPrimary
                )

                if (message.citations.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "CITED OFFLINE SOURCES",
                        style = MaterialTheme.typography.labelSmall,
                        color = TurnedOffColors.TextMuted
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        message.citations.forEach { citation ->
                            CitationCard(citation = citation, onClick = { onOpenCitation(citation.articleId) })
                        }
                    }
                }

                if (message.canQueue && !message.queuedQuery.isNullOrBlank()) {
                    Button(
                        onClick = { onQueueQuestion(message.queuedQuery) },
                        enabled = !alreadyQueued,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (alreadyQueued) TurnedOffColors.EmeraldDim else TurnedOffColors.Amber,
                            contentColor = if (alreadyQueued) TurnedOffColors.Emerald else TurnedOffColors.Canvas,
                            disabledContainerColor = TurnedOffColors.EmeraldDim,
                            disabledContentColor = TurnedOffColors.Emerald
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = if (alreadyQueued) "Queued for Next Sync" else "Queue for Next Sync",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CitationCard(citation: Citation, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(TurnedOffColors.SurfaceElevated)
            .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(TurnedOffColors.EmeraldDim),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "${citation.index}",
                style = MaterialTheme.typography.labelSmall,
                color = TurnedOffColors.Emerald,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = citation.title,
                style = MaterialTheme.typography.labelMedium,
                color = TurnedOffColors.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${citation.sourceName} · ${OfflineSynthesizer.formatShortDate(citation.publishedAt)}",
                style = MaterialTheme.typography.labelSmall,
                color = TurnedOffColors.TextSecondary
            )
        }
    }
}
