package com.turnedoff.app.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.turnedoff.app.TurnedOffApp
import java.util.Locale

/**
 * In-app voice controller for the Ask & JARVIS tabs.
 *
 * Uses strict synchronous mic handoff (`JarvisVoiceService.inAppMicOwnsEngine`) so background
 * service pauses never kill active in-app recording:
 * 1. Modern Neural Offline ASR (Sherpa-ONNX Streaming Zipformer2 · ~68 MB)
 * 2. Compact Offline Vosk ASR (~41 MB)
 * 3. Android On-Device / System SpeechRecognizer fallback
 */
class JarvisInAppVoiceController(
    private val app: TurnedOffApp,
    private val onTranscriptReady: (String) -> Unit
) {
    private val context: Context = app.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var systemRecognizer: SpeechRecognizer? = null
    private var usingNeural = false
    private var usingVosk = false
    private var latestPartial = ""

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
                    JarvisVoiceService.inAppMicOwnsEngine.set(false)
                    JarvisVoiceService.resumeAfterInApp(context)
                    it.copy(mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE)
                }
            }
        }
    )

    private val offlineListener = object : VoskOfflineVoiceEngine.Listener {
        override fun onEngineReady(mode: VoskOfflineVoiceEngine.ListenMode) {
            mainHandler.post {
                val engineLabel = if (usingNeural) "Neural Zipformer2 Dictation Active" else "Vosk Offline Dictation Active"
                val readyHint = if (usingNeural) "Listening (Neural)... speak naturally." else "Listening offline... speak your question."
                JarvisStateBus.update {
                    it.copy(
                        engineStatus = engineLabel,
                        liveSubtitle = if (latestPartial.isBlank()) readyHint else "\"$latestPartial\""
                    )
                }
            }
        }

        override fun onMicLevel(level: Float) {
            JarvisStateBus.update { it.copy(micLevel = level) }
        }

        override fun onWakePhraseDetected(trailingCommand: String) = Unit

        override fun onDictationPartial(partialText: String) {
            mainHandler.post {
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
                val resolved = finalText.trim().ifBlank { latestPartial.trim() }
                latestPartial = ""
                if (!JarvisStateBus.state.value.isBackgroundRunning) {
                    app.neuralVoiceEngine.stop()
                    app.voskEngine.stop()
                }
                if (resolved.isNotBlank()) {
                    val wake = WakePhraseMatcher.match(resolved)
                    val stripped = if (wake.matched && wake.trailingCommand.isNotBlank()) {
                        wake.trailingCommand
                    } else resolved
                    val cleanQuery = SpokenTextNormalizer.normalize(stripped).ifBlank { stripped }
                    JarvisStateBus.update {
                        it.copy(
                            mode = JarvisMode.THINKING,
                            lastTranscript = cleanQuery,
                            liveSubtitle = "Thinking: \"$cleanQuery\""
                        )
                    }
                    onTranscriptReady(cleanQuery)
                } else {
                    JarvisVoiceService.inAppMicOwnsEngine.set(false)
                    JarvisVoiceService.resumeAfterInApp(context)
                    JarvisStateBus.update {
                        it.copy(
                            mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                            liveSubtitle = "Didn't catch any speech. Tap the mic to speak again."
                        )
                    }
                }
            }
        }

        override fun onEngineError(message: String) {
            mainHandler.post {
                JarvisVoiceService.inAppMicOwnsEngine.set(false)
                JarvisVoiceService.resumeAfterInApp(context)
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

    fun startListening(isOffline: Boolean) {
        mainHandler.post {
            speaker.stop()
            stopSystemListeningInternal()
            latestPartial = ""

            // Synchronously claim engine ownership BEFORE pauseForInApp so async intents NEVER kill in-app mic!
            JarvisVoiceService.inAppMicOwnsEngine.set(true)
            JarvisVoiceService.pauseForInApp(context)

            val neuralPaths = app.offlineVoiceModelManager.getNeuralModelPaths()
            val voskPath = app.offlineVoiceModelManager.getVoiceModelPath()
            val preferGoogleSpeech = app.preferences.settings.value.jarvisPreferNeuralVoice

            if (!preferGoogleSpeech) {
                if (neuralPaths != null && startNeuralDirect(neuralPaths)) return@post
                if (voskPath != null && startVoskDirect(voskPath)) return@post
            }

            // Fallback (or explicit Google Speech preference): try system SpeechRecognizer
            app.neuralVoiceEngine.stop()
            app.voskEngine.stop()
            val sr = createBestSystemRecognizer(isOnline = !isOffline)
            if (sr == null) {
                if (neuralPaths != null && startNeuralDirect(neuralPaths)) return@post
                if (voskPath != null && startVoskDirect(voskPath)) return@post
                val hint = "Install the Neural Offline Voice Pack (~68 MB) in the JARVIS tab to talk offline & online!"
                JarvisVoiceService.inAppMicOwnsEngine.set(false)
                JarvisVoiceService.resumeAfterInApp(context)
                JarvisStateBus.update {
                    it.copy(
                        mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                        liveSubtitle = hint,
                        statusNote = hint
                    )
                }
                return@post
            }

            usingNeural = false
            usingVosk = false
            JarvisStateBus.update {
                it.copy(
                    mode = JarvisMode.COMMAND_LISTENING,
                    liveSubtitle = "Listening... speak your question.",
                    engineStatus = if (isOffline) "On-Device Speech Active" else "Google Speech Active",
                    statusNote = null
                )
            }

            try {
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) {
                        val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        JarvisStateBus.update { it.copy(micLevel = norm) }
                    }
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (partial.isNotBlank()) {
                            latestPartial = partial
                            JarvisStateBus.update {
                                it.copy(liveSubtitle = "\"$partial\"", lastTranscript = partial)
                            }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                            .ifBlank { latestPartial }
                        latestPartial = ""
                        stopSystemListeningInternal()
                        if (text.isNotBlank()) {
                            val wake = WakePhraseMatcher.match(text)
                            val stripped = if (wake.matched && wake.trailingCommand.isNotBlank()) {
                                wake.trailingCommand
                            } else text
                            val finalQuery = SpokenTextNormalizer.normalize(stripped).ifBlank { stripped }
                            JarvisStateBus.update {
                                it.copy(
                                    mode = JarvisMode.THINKING,
                                    lastTranscript = finalQuery,
                                    liveSubtitle = "Thinking: \"$finalQuery\""
                                )
                            }
                            onTranscriptReady(finalQuery)
                        } else {
                            JarvisVoiceService.inAppMicOwnsEngine.set(false)
                            JarvisVoiceService.resumeAfterInApp(context)
                            JarvisStateBus.update {
                                it.copy(
                                    mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                                    liveSubtitle = "Didn't catch that. Tap the mic to try again."
                                )
                            }
                        }
                    }

                    override fun onError(error: Int) {
                        val fallbackText = latestPartial.trim()
                        latestPartial = ""
                        stopSystemListeningInternal()
                        if (fallbackText.isNotBlank()) {
                            val normalized = SpokenTextNormalizer.normalize(fallbackText).ifBlank { fallbackText }
                            JarvisStateBus.update {
                                it.copy(
                                    mode = JarvisMode.THINKING,
                                    lastTranscript = normalized,
                                    liveSubtitle = "Thinking: \"$normalized\""
                                )
                            }
                            onTranscriptReady(normalized)
                            return
                        }

                        if (neuralPaths != null && startNeuralDirect(neuralPaths)) return
                        if (voskPath != null && startVoskDirect(voskPath)) return

                        JarvisVoiceService.inAppMicOwnsEngine.set(false)
                        JarvisVoiceService.resumeAfterInApp(context)
                        val offlineErr = error == SpeechRecognizer.ERROR_NETWORK ||
                            error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                        val msg = if (offlineErr || isOffline) {
                            "Device speech unavailable offline. Install the Neural Voice Pack (~68 MB) in the JARVIS tab!"
                        } else {
                            "Couldn't hear speech. Tap the mic to try again."
                        }
                        JarvisStateBus.update {
                            it.copy(
                                mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                                liveSubtitle = msg,
                                statusNote = msg
                            )
                        }
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
                    if (isOffline) {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                }
                systemRecognizer = sr
                sr.startListening(intent)
            } catch (_: Throwable) {
                if (neuralPaths != null && startNeuralDirect(neuralPaths)) return@post
                if (voskPath != null && startVoskDirect(voskPath)) return@post
                JarvisVoiceService.inAppMicOwnsEngine.set(false)
                JarvisVoiceService.resumeAfterInApp(context)
                JarvisStateBus.update {
                    it.copy(
                        mode = JarvisMode.IDLE,
                        liveSubtitle = "Unable to start microphone.",
                        statusNote = "Unable to start microphone."
                    )
                }
            }
        }
    }

    private fun startNeuralDirect(paths: NeuralVoiceModelPaths): Boolean {
        app.voskEngine.stop()
        usingNeural = true
        usingVosk = false
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.COMMAND_LISTENING,
                liveSubtitle = "Listening (Neural)... speak naturally.",
                engineStatus = "Neural Zipformer2 Dictation Active",
                statusNote = null
            )
        }
        val ok = app.neuralVoiceEngine.start(paths, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, offlineListener)
        if (!ok) {
            usingNeural = false
        }
        return ok
    }

    private fun startVoskDirect(voskPath: String): Boolean {
        app.neuralVoiceEngine.stop()
        usingNeural = false
        usingVosk = true
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.COMMAND_LISTENING,
                liveSubtitle = "Listening offline... speak your question.",
                engineStatus = "Vosk Offline Dictation Active",
                statusNote = null
            )
        }
        val ok = app.voskEngine.start(voskPath, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, offlineListener)
        if (!ok) {
            usingVosk = false
        }
        return ok
    }

    fun speak(text: String) {
        if (text.isBlank()) {
            JarvisVoiceService.inAppMicOwnsEngine.set(false)
            JarvisVoiceService.resumeAfterInApp(context)
            return
        }
        speaker.speak(text)
    }

    fun finishDictationNow() {
        when {
            usingNeural -> app.neuralVoiceEngine.forceFinishDictation()
            usingVosk -> app.voskEngine.forceFinishDictation()
            latestPartial.isNotBlank() -> {
                val text = SpokenTextNormalizer.normalize(latestPartial.trim()).ifBlank { latestPartial.trim() }
                latestPartial = ""
                stopSystemListeningInternal()
                onTranscriptReady(text)
            }
            else -> stopAll()
        }
    }

    fun stopAll() {
        mainHandler.post {
            stopSystemListeningInternal()
            JarvisVoiceService.inAppMicOwnsEngine.set(false)
            if (!JarvisStateBus.state.value.isBackgroundRunning) {
                app.neuralVoiceEngine.stop()
                app.voskEngine.stop()
            } else {
                JarvisVoiceService.resumeAfterInApp(context)
            }
            speaker.stop()
            JarvisStateBus.update {
                it.copy(
                    mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                    liveSubtitle = ""
                )
            }
        }
    }

    fun release() {
        mainHandler.post {
            JarvisVoiceService.inAppMicOwnsEngine.set(false)
            stopSystemListeningInternal()
            speaker.shutdown()
        }
    }

    private fun createBestSystemRecognizer(isOnline: Boolean): SpeechRecognizer? {
        if (isOnline) {
            val standardOk = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
            if (standardOk) {
                val created = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
                if (created != null) return created
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val onDeviceOk = runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
            if (onDeviceOk) {
                val created = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) }.getOrNull()
                if (created != null) return created
            }
        }
        val standardOk = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
        if (standardOk) {
            return runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        }
        return null
    }

    private fun stopSystemListeningInternal() {
        runCatching {
            systemRecognizer?.cancel()
            systemRecognizer?.destroy()
        }
        systemRecognizer = null
    }
}
