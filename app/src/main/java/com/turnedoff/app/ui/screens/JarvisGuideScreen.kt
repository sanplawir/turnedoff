package com.turnedoff.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import com.turnedoff.app.ui.MainUiState
import com.turnedoff.app.ui.components.JarvisRobotOrbCompose
import com.turnedoff.app.ui.components.StatusPill
import com.turnedoff.app.ui.theme.TurnedOffColors
import com.turnedoff.app.voice.JarvisMode
import com.turnedoff.app.voice.OfflineVoiceTier

@Composable
fun JarvisGuideScreen(
    state: MainUiState,
    hasMicPermission: Boolean,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    hasCameraPermission: Boolean,
    onToggleBackgroundJarvis: (Boolean) -> Unit,
    onToggleAutoSpeak: (Boolean) -> Unit,
    onToggleDeviceControl: (Boolean) -> Unit,
    onTogglePreferNeuralVoice: (Boolean) -> Unit,
    onTalkInAppNow: () -> Unit,
    onSummonFloatingJarvis: () -> Unit,
    onStopVoice: () -> Unit,
    onDownloadOfflineVoicePack: (OfflineVoiceTier) -> Unit,
    onCancelVoicePackDownload: () -> Unit,
    onDeleteOfflineVoicePack: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestCameraPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val voice = state.jarvisVoiceState

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(TurnedOffColors.Canvas),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // JARVIS Hero Orb & Live Subtitle Status Card
        item(key = "jarvis_hero") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(TurnedOffColors.Surface)
                    .border(1.dp, TurnedOffColors.Cyan.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                JarvisRobotOrbCompose(mode = voice.mode, size = 86.dp)

                Text(
                    text = "JARVIS Offline Voice",
                    style = MaterialTheme.typography.titleLarge,
                    color = TurnedOffColors.TextPrimary
                )

                val (pillLabel, pillAccent, pillBg) = when (voice.mode) {
                    JarvisMode.SPEAKING -> Triple("SPEAKING", TurnedOffColors.Emerald, TurnedOffColors.EmeraldDim)
                    JarvisMode.COMMAND_LISTENING -> Triple(
                        if (state.isOfflineVoicePackInstalled) "LISTENING 100% OFFLINE" else "LISTENING",
                        TurnedOffColors.Cyan,
                        TurnedOffColors.CyanDim
                    )
                    JarvisMode.THINKING -> Triple("THINKING", TurnedOffColors.Amber, TurnedOffColors.AmberDim)
                    JarvisMode.WAKE_LISTENING -> Triple(
                        if (state.isOfflineVoicePackInstalled) "OFFLINE STANDBY · SAY \"JARVIS ASSEMBLE\""
                        else "STANDBY · SAY \"JARVIS ASSEMBLE\"",
                        TurnedOffColors.Emerald,
                        TurnedOffColors.EmeraldDim
                    )
                    JarvisMode.IDLE -> Triple(
                        if (voice.isBackgroundRunning) "BACKGROUND STANDBY" else "BACKGROUND OFF",
                        TurnedOffColors.TextSecondary,
                        TurnedOffColors.SurfaceElevated
                    )
                }
                StatusPill(label = pillLabel, accent = pillAccent, background = pillBg)

                if (voice.engineStatus.isNotBlank()) {
                    Text(
                        text = voice.engineStatus,
                        style = MaterialTheme.typography.labelSmall,
                        color = TurnedOffColors.TextSecondary
                    )
                }

                if (voice.isBackgroundRunning || voice.mode == JarvisMode.COMMAND_LISTENING || voice.mode == JarvisMode.WAKE_LISTENING) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "LIVE MICROPHONE INPUT",
                                style = MaterialTheme.typography.labelSmall,
                                color = TurnedOffColors.TextMuted
                            )
                            Text(
                                text = if (voice.micLevel > 0.08f) "Voice Detected" else "Listening...",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (voice.micLevel > 0.08f) TurnedOffColors.Emerald else TurnedOffColors.TextSecondary
                            )
                        }
                        LinearProgressIndicator(
                            progress = { voice.micLevel.coerceIn(0.03f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(6.dp)),
                            color = if (voice.micLevel > 0.08f) TurnedOffColors.Emerald else TurnedOffColors.Cyan,
                            trackColor = TurnedOffColors.Canvas
                        )
                    }
                }

                if (voice.liveSubtitle.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(TurnedOffColors.Canvas)
                            .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(12.dp))
                            .padding(12.dp)
                    ) {
                        Text(
                            text = "LIVE SUBTITLES",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.Cyan
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = voice.liveSubtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = TurnedOffColors.TextPrimary
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onTalkInAppNow,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TurnedOffColors.Cyan,
                            contentColor = TurnedOffColors.Canvas
                        )
                    ) {
                        Text("Talk to JARVIS", fontWeight = FontWeight.SemiBold)
                    }

                    if (voice.mode == JarvisMode.SPEAKING || voice.mode == JarvisMode.COMMAND_LISTENING) {
                        OutlinedButton(
                            onClick = onStopVoice,
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Coral)
                        ) {
                            Text("Stop", color = TurnedOffColors.Coral)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onSummonFloatingJarvis,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Emerald.copy(alpha = 0.6f))
                        ) {
                            Text("Test Robot Popup", color = TurnedOffColors.Emerald)
                        }
                    }
                }
            }
        }

        // Embedded 100% Offline Voice Pack (Vosk) Card
        item(key = "offline_voice_pack") {
            val activeTier = state.installedVoiceTier
            GuideCard(title = "100% Offline Speech Engine (Instant Zero-Lag Mic)") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when (activeTier) {
                                OfflineVoiceTier.HD -> "HD Accuracy Voice Pack Active (~125 MB)"
                                OfflineVoiceTier.COMPACT -> "Compact Voice Pack Active (~41 MB)"
                                null -> "Install Offline Speech Engine"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = when (activeTier) {
                                OfflineVoiceTier.HD -> "${ModelManager.formatBytes(state.offlineVoicePackBytes)} on device · Dynamic Large-Graph English model (7.8% WER) with 0ms non-stop mic & N-best command reranking."
                                OfflineVoiceTier.COMPACT -> "${ModelManager.formatBytes(state.offlineVoicePackBytes)} on device · Upgrade to HD Accuracy (~125 MB) below for much better real-time word recognition!"
                                null -> "Runs continuously on your phone with zero internet, zero Google lag, and instant real-time captions. Choose HD Accuracy (Recommended) or Compact."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                    if (activeTier != null) {
                        StatusPill(
                            label = if (activeTier == OfflineVoiceTier.HD) "HD READY" else "COMPACT",
                            accent = TurnedOffColors.Emerald,
                            background = TurnedOffColors.EmeraldDim
                        )
                    }
                }

                if (state.isDownloadingVoicePack) {
                    LinearProgressIndicator(
                        progress = { state.voicePackProgress },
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
                            text = state.voicePackStatusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.Cyan,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onCancelVoicePackDownload) {
                            Text("Cancel", color = TurnedOffColors.Coral)
                        }
                    }
                } else {
                    if (activeTier != OfflineVoiceTier.HD) {
                        Button(
                            onClick = { onDownloadOfflineVoicePack(OfflineVoiceTier.HD) },
                            enabled = state.networkStatus.isOnline,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TurnedOffColors.Emerald,
                                contentColor = TurnedOffColors.Canvas
                            )
                        ) {
                            Text(
                                text = when {
                                    !state.networkStatus.isOnline -> "Connect to Wi-Fi to Download HD Pack (~125 MB)"
                                    activeTier == OfflineVoiceTier.COMPACT -> "Upgrade to HD Accuracy Voice Pack (~125 MB)"
                                    else -> "Install HD Accuracy Voice Pack (~125 MB · Best)"
                                },
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    if (activeTier == null) {
                        OutlinedButton(
                            onClick = { onDownloadOfflineVoicePack(OfflineVoiceTier.COMPACT) },
                            enabled = state.networkStatus.isOnline,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                        ) {
                            Text(
                                "Install Compact Pack Instead (~41 MB)",
                                color = TurnedOffColors.TextPrimary,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = onDeleteOfflineVoicePack,
                            shape = RoundedCornerShape(10.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                        ) {
                            Text("Remove Offline Voice Pack", color = TurnedOffColors.TextSecondary, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }

        // Background Wake-Phrase Toggle Card
        item(key = "jarvis_controls") {
            GuideCard(title = "Voice & Background Controls") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Run JARVIS in Background",
                            style = MaterialTheme.typography.bodyLarge,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = "Listen continuously for \"Jarvis Assemble\" even offline and outside the app, popping up the floating robot orb with live subtitles.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                    Switch(
                        checked = state.settings.jarvisBackgroundEnabled && voice.isBackgroundRunning,
                        onCheckedChange = onToggleBackgroundJarvis,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = TurnedOffColors.Canvas,
                            checkedTrackColor = TurnedOffColors.Emerald
                        )
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Speak Replies Out Loud",
                            style = MaterialTheme.typography.bodyLarge,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = "Read JARVIS voice answers aloud with synchronized live subtitles.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                    Switch(
                        checked = state.settings.jarvisAutoSpeak,
                        onCheckedChange = onToggleAutoSpeak,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = TurnedOffColors.Canvas,
                            checkedTrackColor = TurnedOffColors.Cyan
                        )
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Use Google SpeechRecognizer (Optional)",
                            style = MaterialTheme.typography.bodyLarge,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = "OFF (Recommended): Keeps 0ms instant continuous Vosk mic active so first words like \"set an...\" are never clipped. Turn ON only if you prefer cloud Google Speech.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                    Switch(
                        checked = state.settings.jarvisPreferNeuralVoice,
                        onCheckedChange = onTogglePreferNeuralVoice,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = TurnedOffColors.Canvas,
                            checkedTrackColor = TurnedOffColors.Cyan
                        )
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Allow JARVIS Device Control",
                            style = MaterialTheme.typography.bodyLarge,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = "Strictly wake-gated: ONLY executes after you say \"Jarvis Assemble\" and the popup appears. Lets you open apps, search YouTube/Google/Spotify/Maps, toggle flashlight, set timers/alarms, and control music.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                    Switch(
                        checked = state.settings.jarvisDeviceControlEnabled,
                        onCheckedChange = onToggleDeviceControl,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = TurnedOffColors.Canvas,
                            checkedTrackColor = TurnedOffColors.Emerald
                        )
                    )
                }
            }
        }

        // Permissions Setup Checklist
        item(key = "permissions_setup") {
            GuideCard(title = "Quick Permission Setup") {
                PermissionRow(
                    title = "1. Microphone Access",
                    detail = "Needed so JARVIS can hear your voice dictation and \"Jarvis Assemble\".",
                    granted = hasMicPermission,
                    actionLabel = "Grant Mic",
                    onClick = onRequestMicPermission
                )
                PermissionRow(
                    title = "2. Floating Robot Overlay",
                    detail = "Allows the small JARVIS robot circle & speaking subtitles to appear over any screen.",
                    granted = hasOverlayPermission,
                    actionLabel = "Enable Overlay",
                    onClick = onRequestOverlayPermission
                )
                PermissionRow(
                    title = "3. Notifications (Optional)",
                    detail = "Shows quick Summon / Turn Off controls while background JARVIS is active.",
                    granted = hasNotificationPermission,
                    actionLabel = "Allow Alerts",
                    onClick = onRequestNotificationPermission
                )
                PermissionRow(
                    title = "4. Camera / Flashlight (Optional)",
                    detail = "Only needed if you want to say \"Turn on flashlight\" after summoning JARVIS.",
                    granted = hasCameraPermission,
                    actionLabel = "Grant Camera",
                    onClick = onRequestCameraPermission
                )
            }
        }

        // Complete In-App Instructions
        item(key = "jarvis_instructions") {
            GuideCard(title = "How to Use JARVIS Offline (Instructions)") {
                InstructionStep(
                    number = "1",
                    heading = "Install the 41 MB Offline Voice Pack (Once)",
                    body = "Tap \"Install Offline Voice Pack\" above while connected to Wi-Fi. Unlike cloud voice assistants, turnedoff runs Vosk speech recognition 100% locally on your phone's CPU—zero internet, zero beeps, and zero timeouts even in Airplane Mode."
                )
                InstructionStep(
                    number = "2",
                    heading = "Summon JARVIS Anywhere with \"Jarvis Assemble\"",
                    body = "Grant Microphone + Floating Robot Overlay permissions, then toggle \"Run JARVIS in Background\" ON. From any screen—even offline—say \"Jarvis Assemble\" (or ask in one breath: \"Jarvis Assemble, what is 25 times 4?\"). The animated robot orb pops up immediately and speaks back with live subtitles."
                )
                InstructionStep(
                    number = "3",
                    heading = "Live Offline Voice Dictation in Ask Tab",
                    body = "Tap the glowing Mic icon next to the chat box anytime. Watch your spoken words appear live as you speak—pause for 1.5 seconds and JARVIS answers automatically."
                )
                InstructionStep(
                    number = "4",
                    heading = "Unlock Deep Independent Offline Thinking",
                    body = "Go to the Models tab and download Qwen 2.5 1.5B (Recommended) or 0.5B over Wi-Fi so JARVIS understands depth, multi-turn follow-ups, coding, science, and everyday advice completely offline—while never inventing live breaking news."
                )
                InstructionStep(
                    number = "5",
                    heading = "Wake-Gated Device Control (Permission-Only)",
                    body = "Enable \"Allow JARVIS Device Control\" above. Always summon JARVIS first by saying \"Jarvis Assemble\" so the floating robot popup appears—then command: \"Open YouTube\", \"Search lofi beats on YouTube\", \"Search pizza near me on Maps\", \"Turn on flashlight\", \"Set a timer for 5 minutes\", \"Set an alarm for 7:30 AM\", \"Pause music\", or \"Open Wi-Fi settings\"."
                )
                InstructionStep(
                    number = "6",
                    heading = "Battery & Privacy Control",
                    body = "Turn Background JARVIS or Device Control OFF anytime using the switches above or the notification bar. All voice audio is processed strictly in RAM on your phone and never uploaded."
                )
            }
        }
    }
}

@Composable
private fun GuideCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(TurnedOffColors.Surface)
            .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = title, style = MaterialTheme.typography.titleMedium, color = TurnedOffColors.TextPrimary)
        content()
    }
}

@Composable
private fun PermissionRow(
    title: String,
    detail: String,
    granted: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(TurnedOffColors.Canvas)
            .border(
                1.dp,
                if (granted) TurnedOffColors.Emerald.copy(alpha = 0.4f) else TurnedOffColors.Border,
                RoundedCornerShape(12.dp)
            )
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = TurnedOffColors.TextPrimary)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = TurnedOffColors.TextSecondary)
        }
        if (granted) {
            StatusPill(label = "READY", accent = TurnedOffColors.Emerald, background = TurnedOffColors.EmeraldDim)
        } else {
            OutlinedButton(
                onClick = onClick,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                shape = RoundedCornerShape(10.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Cyan)
            ) {
                Text(actionLabel, style = MaterialTheme.typography.labelSmall, color = TurnedOffColors.Cyan)
            }
        }
    }
}

@Composable
private fun InstructionStep(number: String, heading: String, body: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = number,
            style = MaterialTheme.typography.labelMedium,
            color = TurnedOffColors.Canvas,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(TurnedOffColors.Cyan)
                .padding(horizontal = 8.dp, vertical = 3.dp)
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(heading, style = MaterialTheme.typography.labelMedium, color = TurnedOffColors.TextPrimary)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = TurnedOffColors.TextSecondary)
        }
    }
}
