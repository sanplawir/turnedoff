package com.turnedoff.app.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.turnedoff.app.TurnedOffApp
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app voice controller for the Ask & JARVIS tabs.
 *
 * Strictly uses our on-device offline speech transcribers ONLY (Google SpeechRecognizer removed):
 * 1. Modern Neural Offline ASR (Sherpa-ONNX Streaming Zipformer2 · ~68 MB)
 * 2. Compact Offline Vosk ASR (~41 MB)
 *
 * Uses [SharedAudioInputManager] off the Main Thread so tapping the Ask mic NEVER freezes Compose UI,
 * cleanly pauses background "Jarvis Assemble" standby, takes exclusive CONVERSATION_MIC ownership,
 * and resumes background standby afterward.
 */
class JarvisInAppVoiceController(
    private val app: TurnedOffApp,
    private val onTranscriptReady: (String) -> Unit
) {
    private val context: Context = app.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val micExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jarvis-inapp-mic").apply { isDaemon = true }
    }
    private val isListeningForConversation = AtomicBoolean(false)
    @Volatile
    private var usingNeural = false
    @Volatile
    private var usingVosk = false
    @Volatile
    private var latestPartial = ""

    private fun releaseAudioManagerOwnership(resumeBackground: Boolean) {
        isListeningForConversation.set(false)
        JarvisVoiceService.inAppMicOwnsEngine.set(false)
        app.audioInputManager.release(AudioInputOwner.CONVERSATION_MIC, resumeBackground = resumeBackground)
        if (resumeBackground) {
            JarvisVoiceService.resumeAfterInApp(context)
        }
    }

    private fun stopLocalRecordersOnly(keepEngineWarmForBackground: Boolean = false) {
        isListeningForConversation.set(false)
        if (usingNeural) {
            if (keepEngineWarmForBackground && JarvisStateBus.state.value.isBackgroundRunning) {
                app.neuralVoiceEngine.setPaused(true)
            } else {
                app.neuralVoiceEngine.stop()
            }
            usingNeural = false
        }
        if (usingVosk) {
            if (keepEngineWarmForBackground && JarvisStateBus.state.value.isBackgroundRunning) {
                app.voskEngine.setPaused(true)
            } else {
                app.voskEngine.stop()
            }
            usingVosk = false
        }
    }

    private val speaker = JarvisSpeaker(
        context = context,
        onSubtitleUpdate = { sub ->
            JarvisStateBus.update { it.copy(liveSubtitle = sub) }
        },
        onSpeakingStateChanged = { speaking ->
            JarvisStateBus.update {
                if (speaking) {
                    it.copy(mode = JarvisMode.SPEAKING)
                } else {
                    micExecutor.execute { releaseAudioManagerOwnership(resumeBackground = true) }
                    it.copy(mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE)
                }
            }
        }
    )

    private val offlineListener = object : VoskOfflineVoiceEngine.Listener {
        override fun onEngineReady(mode: VoskOfflineVoiceEngine.ListenMode) {
            mainHandler.post {
                if (!isListeningForConversation.get()) return@post
                val engineLabel = if (usingNeural) "Neural Zipformer2 Dictation Active" else "Vosk Offline Dictation Active"
                val readyHint = if (usingNeural) "Listening (Neural)... speak naturally." else "Listening offline... speak your question."
                JarvisLog.d("MIC_START", "In-app offline transcriber ready engine=\"$engineLabel\" mode=$mode")
                JarvisStateBus.update {
                    it.copy(
                        mode = JarvisMode.COMMAND_LISTENING,
                        engineStatus = engineLabel,
                        liveSubtitle = if (latestPartial.isBlank()) readyHint else "\"$latestPartial\""
                    )
                }
            }
        }

        override fun onMicLevel(level: Float) {
            if (!isListeningForConversation.get()) return
            JarvisStateBus.update { it.copy(micLevel = level) }
        }

        override fun onWakePhraseDetected(trailingCommand: String) = Unit

        override fun onDictationPartial(partialText: String) {
            mainHandler.post {
                if (!isListeningForConversation.get()) return@post
                latestPartial = partialText
                JarvisStateBus.update {
                    it.copy(
                        mode = JarvisMode.COMMAND_LISTENING,
                        liveSubtitle = "\"$partialText\"",
                        lastTranscript = partialText
                    )
                }
            }
        }

        override fun onDictationFinal(finalText: String) {
            mainHandler.post {
                if (!isListeningForConversation.compareAndSet(true, false)) {
                    JarvisLog.d("TRANSCRIPT", "Ignoring stale in-app onDictationFinal (no longer listening)")
                    return@post
                }
                val resolved = finalText.trim().ifBlank { latestPartial.trim() }
                latestPartial = ""
                JarvisLog.d("TRANSCRIPT", "In-app Conversation mic final=\"$resolved\"")

                if (resolved.isNotBlank()) {
                    val wake = WakePhraseMatcher.match(resolved)
                    val stripped = if (wake.matched && wake.trailingCommand.isNotBlank()) {
                        wake.trailingCommand
                    } else resolved
                    val cleanQuery = SpokenTextNormalizer.normalize(stripped).ifBlank { stripped }
                    micExecutor.execute {
                        stopLocalRecordersOnly(keepEngineWarmForBackground = true)
                        app.audioInputManager.release(AudioInputOwner.CONVERSATION_MIC, resumeBackground = false)
                    }
                    JarvisStateBus.update {
                        it.copy(
                            mode = JarvisMode.THINKING,
                            lastTranscript = cleanQuery,
                            liveSubtitle = "Thinking: \"$cleanQuery\""
                        )
                    }
                    onTranscriptReady(cleanQuery)
                } else {
                    val msg = "Didn't catch any speech. Tap the mic to speak again."
                    JarvisLog.w("TRANSCRIPT", "Empty in-app transcript; reporting visible prompt")
                    micExecutor.execute {
                        stopLocalRecordersOnly(keepEngineWarmForBackground = true)
                        app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, msg)
                        JarvisVoiceService.inAppMicOwnsEngine.set(false)
                        JarvisVoiceService.resumeAfterInApp(context)
                    }
                    JarvisStateBus.update {
                        it.copy(
                            mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                            liveSubtitle = msg,
                            statusNote = msg
                        )
                    }
                }
            }
        }

        override fun onEngineError(message: String) {
            mainHandler.post {
                if (!isListeningForConversation.compareAndSet(true, false) &&
                    app.audioInputManager.currentOwner() != AudioInputOwner.CONVERSATION_MIC
                ) {
                    return@post
                }
                JarvisLog.e("MIC_START", "In-app offline transcriber error: $message")
                micExecutor.execute {
                    stopLocalRecordersOnly(keepEngineWarmForBackground = false)
                    app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, message)
                    JarvisVoiceService.inAppMicOwnsEngine.set(false)
                    JarvisVoiceService.resumeAfterInApp(context)
                }
                JarvisStateBus.update {
                    it.copy(
                        mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                        liveSubtitle = message,
                        statusNote = message
                    )
                }
            }
        }
    }

    fun startListening(isVoicePackDownloading: Boolean = false) {
        if (isVoicePackDownloading) {
            val msg = "Voice pack is still downloading. Wait for it to finish, then tap the mic again."
            JarvisLog.w("MIC_START", "In-app mic start deferred: $msg")
            app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, msg)
            JarvisStateBus.update { it.copy(liveSubtitle = msg, statusNote = msg) }
            return
        }

        mainHandler.post { speaker.stop() }
        latestPartial = ""

        micExecutor.execute {
            val neuralPaths = app.offlineVoiceModelManager.getNeuralModelPaths()
            val voskPath = app.offlineVoiceModelManager.getVoiceModelPath()

            if (neuralPaths == null && voskPath == null) {
                val hint = "No offline voice pack installed. Open the JARVIS tab to download the Neural Voice Pack (~68 MB) or Compact Vosk Pack (~41 MB)."
                JarvisLog.e("MIC_START", "In-app mic cannot start: no offline voice pack installed")
                app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, hint)
                JarvisVoiceService.inAppMicOwnsEngine.set(false)
                mainHandler.post {
                    JarvisStateBus.update {
                        it.copy(
                            mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                            liveSubtitle = hint,
                            statusNote = hint
                        )
                    }
                }
                return@execute
            }

            // Acquire exclusive mic ownership via SharedAudioInputManager off the Main Thread:
            // checks RECORD_AUDIO permission and pauses background "Jarvis Assemble" BEFORE starting.
            JarvisVoiceService.inAppMicOwnsEngine.set(true)
            val acquired = app.audioInputManager.acquire(
                owner = AudioInputOwner.CONVERSATION_MIC,
                engineName = if (neuralPaths != null) "Neural Zipformer2" else "Vosk Offline",
                usesSharedOfflineEngine = true,
                onPreempted = {
                    JarvisLog.d("MIC_START", "CONVERSATION_MIC preempted by another audio consumer")
                    stopLocalRecordersOnly(keepEngineWarmForBackground = false)
                }
            )
            if (acquired.isFailure) {
                val errMsg = acquired.exceptionOrNull()?.message
                    ?: "Microphone permission is required to talk to JARVIS."
                JarvisLog.e("MIC_START", "CONVERSATION_MIC acquire failed: $errMsg")
                JarvisVoiceService.inAppMicOwnsEngine.set(false)
                mainHandler.post {
                    JarvisStateBus.update {
                        it.copy(
                            mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                            liveSubtitle = errMsg,
                            statusNote = errMsg
                        )
                    }
                }
                return@execute
            }

            isListeningForConversation.set(true)

            if (neuralPaths != null && startNeuralDirect(neuralPaths)) return@execute
            if (voskPath != null && startVoskDirect(voskPath)) return@execute

            val failMsg = "Microphone is busy or the offline voice engine failed to start. Tap the mic to retry."
            JarvisLog.e("MIC_START", "In-app mic failed to start both Neural and Vosk engines")
            isListeningForConversation.set(false)
            app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, failMsg)
            JarvisVoiceService.inAppMicOwnsEngine.set(false)
            JarvisVoiceService.resumeAfterInApp(context)
            mainHandler.post {
                JarvisStateBus.update {
                    it.copy(
                        mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                        liveSubtitle = failMsg,
                        statusNote = failMsg
                    )
                }
            }
        }
    }

    private fun startNeuralDirect(paths: NeuralVoiceModelPaths): Boolean {
        app.voskEngine.stop()
        usingNeural = true
        usingVosk = false
        app.audioInputManager.updateEngineName(AudioInputOwner.CONVERSATION_MIC, "Neural Zipformer2")
        mainHandler.post {
            JarvisStateBus.update {
                it.copy(
                    mode = JarvisMode.COMMAND_LISTENING,
                    liveSubtitle = "Listening (Neural)... speak naturally.",
                    engineStatus = "Neural Zipformer2 Dictation Active",
                    statusNote = null
                )
            }
        }
        val ok = app.neuralVoiceEngine.start(paths, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, offlineListener)
        if (!ok) {
            usingNeural = false
            JarvisLog.e("MIC_START", "NeuralOfflineVoiceEngine.start returned false for in-app mic")
        }
        return ok
    }

    private fun startVoskDirect(voskPath: String): Boolean {
        app.neuralVoiceEngine.stop()
        usingNeural = false
        usingVosk = true
        app.audioInputManager.updateEngineName(AudioInputOwner.CONVERSATION_MIC, "Vosk Offline")
        mainHandler.post {
            JarvisStateBus.update {
                it.copy(
                    mode = JarvisMode.COMMAND_LISTENING,
                    liveSubtitle = "Listening offline... speak your question.",
                    engineStatus = "Vosk Offline Dictation Active",
                    statusNote = null
                )
            }
        }
        val ok = app.voskEngine.start(voskPath, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, offlineListener)
        if (!ok) {
            usingVosk = false
            JarvisLog.e("MIC_START", "VoskOfflineVoiceEngine.start returned false for in-app mic")
        }
        return ok
    }

    fun speak(text: String) {
        if (text.isBlank()) {
            micExecutor.execute { releaseAudioManagerOwnership(resumeBackground = true) }
            return
        }
        speaker.speak(text)
    }

    fun finishDictationNow() {
        JarvisLog.d("MIC_START", "finishDictationNow called (usingNeural=$usingNeural usingVosk=$usingVosk)")
        when {
            usingNeural -> app.neuralVoiceEngine.forceFinishDictation()
            usingVosk -> app.voskEngine.forceFinishDictation()
            else -> stopAll()
        }
    }

    fun stopAll() {
        mainHandler.post { speaker.stop() }
        micExecutor.execute {
            stopLocalRecordersOnly(keepEngineWarmForBackground = true)
            app.audioInputManager.clearError()
            releaseAudioManagerOwnership(resumeBackground = true)
            mainHandler.post {
                JarvisStateBus.update {
                    it.copy(
                        mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                        liveSubtitle = ""
                    )
                }
            }
        }
    }

    fun release() {
        mainHandler.post { speaker.shutdown() }
        micExecutor.execute {
            stopLocalRecordersOnly(keepEngineWarmForBackground = false)
            releaseAudioManagerOwnership(resumeBackground = true)
        }
    }
}
