package com.turnedoff.app.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class JarvisMode {
    IDLE,
    WAKE_LISTENING,
    COMMAND_LISTENING,
    THINKING,
    SPEAKING
}

data class JarvisVoiceState(
    val isBackgroundRunning: Boolean = false,
    val mode: JarvisMode = JarvisMode.IDLE,
    val liveSubtitle: String = "",
    val lastTranscript: String = "",
    val micLevel: Float = 0f,
    val engineStatus: String = "Offline Engine Idle",
    val isOverlayShowing: Boolean = false,
    val statusNote: String? = null
)

object JarvisStateBus {
    private val _state = MutableStateFlow(JarvisVoiceState())
    val state: StateFlow<JarvisVoiceState> = _state.asStateFlow()

    fun update(transform: (JarvisVoiceState) -> JarvisVoiceState) {
        _state.update(transform)
    }
}
