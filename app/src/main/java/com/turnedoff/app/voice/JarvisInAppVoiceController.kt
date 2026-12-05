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
 * Uses the embedded 100% offline Vosk + AudioRecord engine whenever the 41 MB Offline Voice Pack
 * is installed (works in full Airplane Mode with live word-by-word dictation and zero timeouts).
 * Falls back cleanly to Android's On-Device SpeechRecognizer (API 31+) / System SpeechRecognizer
 * (properly discoverable via AndroidManifest <queries>).
 */
class JarvisInAppVoiceController(
    private val app: TurnedOffApp,
    private val onTranscriptReady: (String) -> Unit
) {
    private val context: Context = app.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var systemRecognizer: SpeechRecognizer? = null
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
                    JarvisVoiceService.resumeAfterInApp(context)
                    it.copy(mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE)
                }
            }
        }
    )

    private val voskListener = object : VoskOfflineVoiceEngine.Listener {
        override fun onEngineReady(mode: VoskOfflineVoiceEngine.ListenMode) {
            mainHandler.post {
                JarvisStateBus.update {
                    it.copy(
                        engineStatus = "Vosk Offline Dictation Active",
                        liveSubtitle = if (latestPartial.isBlank()) "Listening offline... speak your question." else "\"$latestPartial\""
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

            // Pause background wake service AND release Vosk AudioRecord cleanly so Neural SpeechRecognizer gets clean mic!
            JarvisVoiceService.pauseForInApp(context)

            val voskPath = app.offlineVoiceModelManager.getVoiceModelPath()
            val preferNeural = app.preferences.settings.value.jarvisPreferNeuralVoice

            if (!preferNeural && voskPath != null) {
                startVoskDirect(voskPath)
                return@post
            }

            // Smart Neural Hybrid: try Google Neural SpeechRecognizer (online or Android 12+ on-device) first!
            app.voskEngine.stop()
            val sr = createBestSystemRecognizer(isOnline = !isOffline)
            if (sr == null) {
                if (voskPath != null) {
                    startVoskDirect(voskPath)
                    return@post
                }
                val hint = "Install the 41 MB Offline Voice Pack in the JARVIS tab for built-in offline voice control."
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

            usingVosk = false
            JarvisStateBus.update {
                it.copy(
                    mode = JarvisMode.COMMAND_LISTENING,
                    liveSubtitle = "Listening... speak naturally.",
                    engineStatus = if (isOffline) "On-Device Neural Voice Active" else "Google Neural Voice Active",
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

                        // Seamless instant fallback to embedded Vosk when offline Google pack is missing or service fails!
                        if (voskPath != null &&
                            error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT &&
                            error != SpeechRecognizer.ERROR_NO_MATCH
                        ) {
                            startVoskDirect(voskPath)
                            return
                        }

                        JarvisVoiceService.resumeAfterInApp(context)
                        val offlineErr = error == SpeechRecognizer.ERROR_NETWORK ||
                            error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                        val msg = if (offlineErr || isOffline) {
                            "Device speech failed offline. Open the JARVIS tab and tap Install Offline Voice Pack (41 MB) for 100% offline voice!"
                        } else {
                            "Couldn't hear speech. Tap the mic to try again."
                        }
                        JarvisStateBus.update {
                            it.copy(
                                mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                                liveSubtitle = msg,
                                statusNote = if (offlineErr || isOffline) msg else null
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
                if (voskPath != null) {
                    startVoskDirect(voskPath)
                } else {
                    JarvisVoiceService.resumeAfterInApp(context)
                    JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = "") }
                }
            }
        }
    }

    private fun startVoskDirect(voskPath: String) {
        usingVosk = true
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.COMMAND_LISTENING,
                liveSubtitle = "Listening offline (Vosk)... speak your question.",
                engineStatus = "Vosk Offline Dictation Active",
                statusNote = null
            )
        }
        val ok = app.voskEngine.start(voskPath, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, voskListener)
        if (!ok) {
            usingVosk = false
            JarvisVoiceService.resumeAfterInApp(context)
            JarvisStateBus.update {
                it.copy(
                    mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                    liveSubtitle = "Unable to open microphone."
                )
            }
        }
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        speaker.speak(text)
    }

    fun finishDictationNow() {
        if (usingVosk) {
            app.voskEngine.forceFinishDictation()
        } else if (latestPartial.isNotBlank()) {
            val text = latestPartial.trim()
            latestPartial = ""
            stopSystemListeningInternal()
            onTranscriptReady(text)
        }
    }

    fun stopAll() {
        mainHandler.post {
            stopSystemListeningInternal()
            if (!JarvisStateBus.state.value.isBackgroundRunning) {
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
