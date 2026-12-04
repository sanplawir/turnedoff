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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.turnedoff.app.ui.MainUiState
import com.turnedoff.app.ui.components.JarvisRobotOrbCompose
import com.turnedoff.app.ui.components.StatusPill
import com.turnedoff.app.ui.theme.TurnedOffColors
import com.turnedoff.app.voice.JarvisMode

@Composable
fun JarvisGuideScreen(
    state: MainUiState,
    hasMicPermission: Boolean,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    onToggleBackgroundJarvis: (Boolean) -> Unit,
    onToggleAutoSpeak: (Boolean) -> Unit,
    onTalkInAppNow: () -> Unit,
    onSummonFloatingJarvis: () -> Unit,
    onStopVoice: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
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
                    text = "JARVIS Voice Companion",
                    style = MaterialTheme.typography.titleLarge,
                    color = TurnedOffColors.TextPrimary
                )

                val (pillLabel, pillAccent, pillBg) = when (voice.mode) {
                    JarvisMode.SPEAKING -> Triple("SPEAKING", TurnedOffColors.Emerald, TurnedOffColors.EmeraldDim)
                    JarvisMode.COMMAND_LISTENING -> Triple("LISTENING TO YOU", TurnedOffColors.Cyan, TurnedOffColors.CyanDim)
                    JarvisMode.THINKING -> Triple("THINKING", TurnedOffColors.Amber, TurnedOffColors.AmberDim)
                    JarvisMode.WAKE_LISTENING -> Triple("BACKGROUND ACTIVE · SAY \"JARVIS ASSEMBLE\"", TurnedOffColors.Emerald, TurnedOffColors.EmeraldDim)
                    JarvisMode.IDLE -> Triple(
                        if (voice.isBackgroundRunning) "BACKGROUND STANDBY" else "BACKGROUND OFF",
                        TurnedOffColors.TextSecondary,
                        TurnedOffColors.SurfaceElevated
                    )
                }
                StatusPill(label = pillLabel, accent = pillAccent, background = pillBg)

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
                            text = "Listen for \"Jarvis Assemble\" even outside the app and pop up the floating robot orb with live subtitles.",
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
                            text = "Read JARVIS voice answers aloud with synchronized subtitles.",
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
            }
        }

        // Permissions Setup Checklist
        item(key = "permissions_setup") {
            GuideCard(title = "Quick Permission Setup") {
                PermissionRow(
                    title = "1. Microphone Access",
                    detail = "Needed so JARVIS can hear your questions and \"Jarvis Assemble\".",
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
                    detail = "Shows quick Pause/Turn Off controls while background JARVIS is active.",
                    granted = hasNotificationPermission,
                    actionLabel = "Allow Alerts",
                    onClick = onRequestNotificationPermission
                )
            }
        }

        // Complete In-App Instructions
        item(key = "jarvis_instructions") {
            GuideCard(title = "How to Use JARVIS (Instructions)") {
                InstructionStep(
                    number = "1",
                    heading = "Summon JARVIS Anywhere with Voice",
                    body = "Toggle \"Run JARVIS in Background\" ON above. From any screen, say \"Jarvis Assemble\" (or ask in one breath: \"Jarvis Assemble, what is 25 times 4?\"). A small animated robot orb pops up, speaks back, and displays live subtitles."
                )
                InstructionStep(
                    number = "2",
                    heading = "Ask Any Question — Zero Restrictions",
                    body = "Ask simple math (\"1 + 1\", \"15% of 240\", \"sqrt(144)\"), local time/date, science, history, coding, or recent news. When you are ONLINE, JARVIS searches Wikipedia, DuckDuckGo, and News automatically—and permanently saves what it learns into your local offline vault!"
                )
                InstructionStep(
                    number = "3",
                    heading = "Unlock Full Offline Thinking & Reasoning",
                    body = "Go to the Models tab and download Qwen 2.5 (0.5B Compact ~520 MB or 1.5B Standard ~1.5 GB) over Wi-Fi. With a local LLM active, JARVIS thinks and reasons independently on any topic completely offline—while never inventing live scores, weather, or breaking news (offering Queue for Next Sync instead)."
                )
                InstructionStep(
                    number = "4",
                    heading = "Make Voice Work 100% Offline (Android Tip)",
                    body = "For offline voice recognition in Airplane Mode, open Android Settings -> System -> Languages -> Voice input -> Offline speech recognition -> download English (US). Android Text-to-Speech already speaks offline automatically."
                )
                InstructionStep(
                    number = "5",
                    heading = "Battery & Privacy Control",
                    body = "You stay in full control: turn Background JARVIS OFF anytime using the switch above or the \"Turn Off\" button in your notification bar. Your chats and vault stay 100% private on your phone."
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
