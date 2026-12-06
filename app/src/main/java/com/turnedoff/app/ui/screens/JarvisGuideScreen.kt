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
import com.turnedoff.app.voice.SpeakerVerificationEngine
import com.turnedoff.app.voice.VoiceprintDecision
import com.turnedoff.app.voice.VoiceprintSensitivity

@Composable
fun JarvisGuideScreen(
    state: MainUiState,
    hasMicPermission: Boolean,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    hasCameraPermission: Boolean,
    hasAccessibilityPermission: Boolean,
    onToggleBackgroundJarvis: (Boolean) -> Unit,
    onToggleAutoSpeak: (Boolean) -> Unit,
    onToggleDeviceControl: (Boolean) -> Unit,
    onTogglePreferNeuralVoice: (Boolean) -> Unit,
    onTalkInAppNow: () -> Unit,
    onSummonFloatingJarvis: () -> Unit,
    onStopVoice: () -> Unit,
    onDownloadNeuralVoicePack: () -> Unit,
    onDownloadOfflineVoicePack: () -> Unit,
    onCancelVoicePackDownload: () -> Unit,
    onDeleteOfflineVoicePack: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestCameraPermission: () -> Unit,
    onRequestAccessibilityPermission: () -> Unit,
    onClearLearnedApps: () -> Unit,
    onDownloadSpeakerModel: () -> Unit,
    onToggleVoiceprint: (Boolean) -> Unit,
    onSelectVoiceprintSensitivity: (VoiceprintSensitivity) -> Unit,
    onStartVoiceprintEnrollment: () -> Unit,
    onRecordEnrollmentPhrase: () -> Unit,
    onStopEnrollmentPhrase: () -> Unit,
    onCancelVoiceprintEnrollment: () -> Unit,
    onDeleteVoiceprint: () -> Unit,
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

        // Modern Neural Offline Speech Engine (Sherpa-ONNX Zipformer2 ~68 MB) Card
        item(key = "offline_voice_pack") {
            GuideCard(title = "Modern Neural Offline Speech (~68 MB)") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                state.isNeuralVoicePackInstalled -> "Neural Zipformer2 Active (~5% WER)"
                                state.isOfflineVoicePackInstalled -> "Compact Vosk Active (~41 MB) · Neural Upgrade Available"
                                else -> "Install Modern Neural English Engine"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = when {
                                state.isNeuralVoicePackInstalled -> "${ModelManager.formatBytes(state.offlineVoicePackBytes)} on device · 2025 streaming Zipformer2 neural transducer with punctuation and crisp offline + online accuracy (~150 MB RAM)."
                                state.isOfflineVoicePackInstalled -> "Upgrade to Sherpa-ONNX Streaming Zipformer2 (~68 MB) for massively better real-time sentence accuracy—works completely offline & inside Ask tab."
                                else -> "One-time ~68 MB neural streaming transformer (Kroko Zipformer2). Accurate punctuation, human sentences, \"Jarvis Assemble\", and works in Airplane Mode."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                    when {
                        state.isNeuralVoicePackInstalled -> StatusPill(label = "NEURAL READY", accent = TurnedOffColors.Emerald, background = TurnedOffColors.EmeraldDim)
                        state.isOfflineVoicePackInstalled -> StatusPill(label = "VOSK BASIC", accent = TurnedOffColors.Cyan, background = TurnedOffColors.CyanDim)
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
                    if (!state.isNeuralVoicePackInstalled) {
                        Button(
                            onClick = onDownloadNeuralVoicePack,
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
                                    !state.networkStatus.isOnline -> "Connect to Wi-Fi Once to Install Neural Voice (~68 MB)"
                                    state.isOfflineVoicePackInstalled -> "Upgrade to Neural Zipformer2 Voice (~68 MB · Recommended)"
                                    else -> "Install Modern Neural Voice Pack (~68 MB)"
                                },
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    if (!state.isOfflineVoicePackInstalled) {
                        OutlinedButton(
                            onClick = onDownloadOfflineVoicePack,
                            enabled = state.networkStatus.isOnline,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                        ) {
                            Text("Or Install Compact Vosk Pack (~41 MB)", color = TurnedOffColors.TextPrimary, style = MaterialTheme.typography.labelMedium)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onDeleteOfflineVoicePack,
                            shape = RoundedCornerShape(10.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Border)
                        ) {
                            Text("Remove Voice Packs", color = TurnedOffColors.TextSecondary, style = MaterialTheme.typography.labelSmall)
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
                            text = "JARVIS automatically toggles to Device Control whenever you give an instruction (and stays in clean Q&A mode for questions). Works for opening apps, searching, flashlight, alarms/timers, music, and cross-app UI control.",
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

                if (state.learnedAppCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Learned App UI Layouts: ${state.learnedAppCount} app(s) (structural IDs only, private content ignored)",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onClearLearnedApps) {
                            Text("Clear", color = TurnedOffColors.Coral)
                        }
                    }
                }
            }
        }

        // Owner Voiceprint (Offline Neural Speaker Verification) & Debug Telemetry Card
        item(key = "owner_voiceprint") {
            val vp = state.voiceprintDebug
            val currentSens = VoiceprintSensitivity.fromName(state.settings.voiceprintSensitivity)
            GuideCard(title = "Owner Voiceprint (Offline Neural Speaker ID)") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                vp.isEnrolled -> "Owner Voiceprint Enrolled (Encrypted AES-GCM)"
                                vp.isModelInstalled -> "WeSpeaker ResNet34-LM Ready (~25.3 MB)"
                                else -> "Install Neural Speaker Model (~25.3 MB)"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = "Uses Sherpa-ONNX neural speaker embeddings + cosine similarity (volume-invariant) so JARVIS obeys only your voice and silently ignores other speakers. Not security authentication—sensitive actions still require on-screen confirmation.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                    StatusPill(
                        label = when {
                            vp.isEnrolled && state.settings.voiceprintEnabled -> "ACTIVE"
                            vp.isEnrolled -> "ENROLLED"
                            vp.isModelInstalled -> "READY"
                            else -> "OPTIONAL"
                        },
                        accent = if (vp.isEnrolled) TurnedOffColors.Emerald else TurnedOffColors.Cyan,
                        background = if (vp.isEnrolled) TurnedOffColors.EmeraldDim else TurnedOffColors.CyanDim
                    )
                }

                if (state.isDownloadingSpeakerModel) {
                    LinearProgressIndicator(
                        progress = { state.speakerModelProgress },
                        modifier = Modifier.fillMaxWidth(),
                        color = TurnedOffColors.Cyan,
                        trackColor = TurnedOffColors.SurfaceElevated
                    )
                    Text(
                        text = state.speakerModelStatusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = TurnedOffColors.Cyan
                    )
                } else if (!vp.isModelInstalled) {
                    Button(
                        onClick = onDownloadSpeakerModel,
                        enabled = state.networkStatus.isOnline,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TurnedOffColors.Cyan,
                            contentColor = TurnedOffColors.Canvas
                        )
                    ) {
                        Text(
                            text = if (state.networkStatus.isOnline) "Download WeSpeaker Neural Model (~25.3 MB)" else "Connect Online Once to Download Speaker Model",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (vp.isModelInstalled) {
                    if (vp.isEnrolled) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Only Obey Enrolled Owner Voice",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = TurnedOffColors.TextPrimary
                                )
                                Text(
                                    text = "Verifies wake + command audio (>=1.5s) before running speech recognition/commands.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TurnedOffColors.TextSecondary
                                )
                            }
                            Switch(
                                checked = state.settings.voiceprintEnabled,
                                onCheckedChange = onToggleVoiceprint,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TurnedOffColors.Canvas,
                                    checkedTrackColor = TurnedOffColors.Emerald
                                )
                            )
                        }

                        // Sensitivity Selector (Strict / Balanced / Relaxed)
                        Text(
                            text = "Verification Sensitivity (Threshold: ${currentSens.threshold})",
                            style = MaterialTheme.typography.labelMedium,
                            color = TurnedOffColors.TextPrimary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            VoiceprintSensitivity.entries.forEach { preset ->
                                val selected = preset == currentSens
                                OutlinedButton(
                                    onClick = { onSelectVoiceprintSensitivity(preset) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        if (selected) TurnedOffColors.Emerald else TurnedOffColors.Border
                                    ),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = if (selected) TurnedOffColors.EmeraldDim else TurnedOffColors.Canvas
                                    )
                                ) {
                                    Text(
                                        text = preset.displayName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (selected) TurnedOffColors.Emerald else TurnedOffColors.TextSecondary
                                    )
                                }
                            }
                        }
                    }

                    // 8-Phrase Guided Enrollment Flow
                    if (state.isEnrollingVoiceprint) {
                        val stepIdx = state.enrollmentStepIndex.coerceIn(0, SpeakerVerificationEngine.ENROLLMENT_PROMPTS.lastIndex)
                        val promptText = SpeakerVerificationEngine.ENROLLMENT_PROMPTS[stepIdx]
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(TurnedOffColors.Canvas)
                                .border(1.dp, TurnedOffColors.Cyan.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "VOICE ENROLLMENT · PHRASE ${stepIdx + 1} OF ${SpeakerVerificationEngine.REQUIRED_ENROLLMENT_PHRASES}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TurnedOffColors.Cyan
                            )
                            LinearProgressIndicator(
                                progress = { stepIdx.toFloat() / SpeakerVerificationEngine.REQUIRED_ENROLLMENT_PHRASES.toFloat() },
                                modifier = Modifier.fillMaxWidth(),
                                color = TurnedOffColors.Emerald,
                                trackColor = TurnedOffColors.SurfaceElevated
                            )
                            Text(
                                text = "\"$promptText\"",
                                style = MaterialTheme.typography.titleMedium,
                                color = TurnedOffColors.TextPrimary
                            )
                            if (state.isRecordingEnrollmentPhrase) {
                                LinearProgressIndicator(
                                    progress = { state.enrollmentMicLevel.coerceIn(0.05f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = TurnedOffColors.Emerald,
                                    trackColor = TurnedOffColors.SurfaceElevated
                                )
                            }
                            if (state.enrollmentFeedback.isNotBlank()) {
                                Text(
                                    text = state.enrollmentFeedback,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TurnedOffColors.Amber
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = if (state.isRecordingEnrollmentPhrase) onStopEnrollmentPhrase else onRecordEnrollmentPhrase,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (state.isRecordingEnrollmentPhrase) TurnedOffColors.Emerald else TurnedOffColors.Cyan,
                                        contentColor = TurnedOffColors.Canvas
                                    )
                                ) {
                                    Text(
                                        text = if (state.isRecordingEnrollmentPhrase) "Done Speaking" else "Record Phrase ${stepIdx + 1}",
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                OutlinedButton(
                                    onClick = onCancelVoiceprintEnrollment,
                                    shape = RoundedCornerShape(10.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Coral)
                                ) {
                                    Text("Cancel", color = TurnedOffColors.Coral)
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = onStartVoiceprintEnrollment,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = TurnedOffColors.Emerald,
                                    contentColor = TurnedOffColors.Canvas
                                )
                            ) {
                                Text(
                                    text = if (vp.isEnrolled) "Re-train Voice" else "Enroll Voice (8 Phrases)",
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            if (vp.isEnrolled) {
                                OutlinedButton(
                                    onClick = onDeleteVoiceprint,
                                    shape = RoundedCornerShape(12.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, TurnedOffColors.Coral)
                                ) {
                                    Text("Delete Voiceprint", color = TurnedOffColors.Coral)
                                }
                            }
                        }
                    }

                    // Speaker Verification Debug Panel
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(TurnedOffColors.Canvas)
                            .border(1.dp, TurnedOffColors.Border, RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "SPEAKER VERIFICATION DEBUG",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.Cyan
                        )
                        val scoreText = vp.lastScore?.let { String.format("%.3f", it) } ?: "—"
                        val decisionText = vp.lastDecision?.name ?: "NO ATTEMPTS YET"
                        val decisionColor = when (vp.lastDecision) {
                            VoiceprintDecision.ACCEPTED -> TurnedOffColors.Emerald
                            VoiceprintDecision.REJECTED, VoiceprintDecision.TOO_SHORT, VoiceprintDecision.ERROR -> TurnedOffColors.Coral
                            else -> TurnedOffColors.TextSecondary
                        }
                        Text(
                            text = "Last Score: $scoreText  ·  Threshold: ${String.format("%.2f", vp.currentThreshold)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TurnedOffColors.TextPrimary
                        )
                        Text(
                            text = "Decision: $decisionText (${vp.lastStage.ifBlank { "IDLE" }})",
                            style = MaterialTheme.typography.labelMedium,
                            color = decisionColor
                        )
                        Text(
                            text = "Utterance: ${String.format("%.2f", vp.lastDurationSeconds)}s  ·  Volume RMS: ${String.format("%.4f", vp.lastInputRms)} (score is volume-invariant)",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.TextSecondary
                        )
                    }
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
                PermissionRow(
                    title = "5. Cross-App UI Controller (Accessibility)",
                    detail = "Lets JARVIS read app screens on command and find/open items inside any app (e.g., Notes, Settings, WhatsApp). Passwords, payments, and delete buttons are always blocked.",
                    granted = hasAccessibilityPermission,
                    actionLabel = "Enable Service",
                    onClick = onRequestAccessibilityPermission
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
                    heading = "Dual-Mode Device & Cross-App Control (Secure)",
                    body = "Enable \"Allow JARVIS Device Control\" and optionally \"JARVIS App Controller\" above. Ask normal questions anytime and JARVIS answers directly; give commands like \"Find in notes app the title steam app and open it\", \"In settings tap battery\", \"Take a note buy milk\", \"Set an alarm for 7:30 AM\", or \"Turn on flashlight\" and JARVIS automatically switches to Device Control."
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
