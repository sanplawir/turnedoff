package com.turnedoff.app.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Lightweight in-app voice controller so users can talk to JARVIS right inside the app
 * with live speaking subtitles even when Background Listening and Overlay are turned OFF.
 */
class JarvisInAppVoiceController(
    private val context: Context,
    private val onTranscriptReady: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    private val speaker = JarvisSpeaker(
        context = context,
        onSubtitleUpdate = { sub ->
            JarvisStateBus.update { it.copy(liveSubtitle = sub) }
        },
        onSpeakingStateChanged = { speaking ->
            JarvisStateBus.update {
                if (speaking) it.copy(mode = JarvisMode.SPEAKING)
                else it.copy(mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE)
            }
        }
    )

    fun startListening(isOffline: Boolean) {
        mainHandler.post {
            speaker.stop()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                JarvisStateBus.update {
                    it.copy(
                        mode = JarvisMode.IDLE,
                        statusNote = "Speech recognition is not available on this device."
                    )
                }
                return@post
            }

            stopListeningInternal()
            JarvisStateBus.update {
                it.copy(
                    mode = JarvisMode.COMMAND_LISTENING,
                    liveSubtitle = "Listening... speak to JARVIS.",
                    statusNote = null
                )
            }

            try {
                val sr = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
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
                            JarvisStateBus.update { it.copy(liveSubtitle = "\"$partial\"") }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        stopListeningInternal()
                        if (text.isNotBlank()) {
                            val wake = WakePhraseMatcher.match(text)
                            val finalQuery = if (wake.matched && wake.trailingCommand.isNotBlank()) {
                                wake.trailingCommand
                            } else text
                            JarvisStateBus.update {
                                it.copy(
                                    mode = JarvisMode.THINKING,
                                    lastTranscript = finalQuery,
                                    liveSubtitle = "Thinking: \"$finalQuery\""
                                )
                            }
                            onTranscriptReady(finalQuery)
                        } else {
                            JarvisStateBus.update {
                                it.copy(
                                    mode = JarvisMode.IDLE,
                                    liveSubtitle = "Didn't catch that. Tap the mic to try again."
                                )
                            }
                        }
                    }

                    override fun onError(error: Int) {
                        stopListeningInternal()
                        JarvisStateBus.update {
                            it.copy(
                                mode = JarvisMode.IDLE,
                                liveSubtitle = "Couldn't hear speech. Tap the mic to speak."
                            )
                        }
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    if (isOffline) {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                }
                recognizer = sr
                sr.startListening(intent)
            } catch (_: Throwable) {
                JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = "") }
            }
        }
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        speaker.speak(text)
    }

    fun stopAll() {
        mainHandler.post {
            stopListeningInternal()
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
            stopListeningInternal()
            speaker.shutdown()
        }
    }

    private fun stopListeningInternal() {
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }
}
