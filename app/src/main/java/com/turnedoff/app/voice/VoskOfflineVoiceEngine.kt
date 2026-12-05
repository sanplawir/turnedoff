package com.turnedoff.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * 100% offline streaming speech recognition engine powered by embedded Vosk + Android AudioRecord.
 * Runs continuously with zero internet, zero Google Speech Services dependency, zero timeouts,
 * and zero system beeps — supporting both continuous "Jarvis Assemble" wake-phrase detection
 * and live streaming offline dictation with smart silence-endpoint detection.
 */
class VoskOfflineVoiceEngine(
    private val context: Context
) {
    enum class ListenMode {
        WAKE_PHRASE,
        COMMAND_DICTATION
    }

    interface Listener {
        fun onWakePhraseDetected(trailingCommand: String)
        fun onDictationPartial(partialText: String)
        fun onDictationFinal(finalText: String)
        fun onEngineError(message: String)
    }

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val currentMode = AtomicReference(ListenMode.WAKE_PHRASE)

    @Volatile
    private var model: Model? = null
    @Volatile
    private var loadedModelPath: String? = null
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var listener: Listener? = null

    fun isModelLoaded(): Boolean = model != null

    fun ensureModelLoaded(modelPath: String): Boolean {
        if (model != null && loadedModelPath == modelPath) return true
        releaseModel()
        return try {
            model = Model(modelPath)
            loadedModelPath = modelPath
            true
        } catch (_: Throwable) {
            model = null
            loadedModelPath = null
            false
        }
    }

    fun start(modelPath: String, mode: ListenMode, listener: Listener): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            listener.onEngineError("Microphone permission is required.")
            return false
        }

        this.listener = listener
        currentMode.set(mode)
        isPaused.set(false)

        if (isRunning.get()) {
            // Already streaming AudioRecord — just switch mode instantaneously!
            return true
        }

        if (!ensureModelLoaded(modelPath)) {
            listener.onEngineError("Offline voice pack failed to load. Try reinstalling it in the JARVIS tab.")
            return false
        }

        isRunning.set(true)
        val thread = Thread({ runAudioLoop() }, "jarvis-vosk-audio")
        workerThread = thread
        thread.start()
        return true
    }

    fun switchMode(mode: ListenMode) {
        currentMode.set(mode)
        isPaused.set(false)
    }

    fun setPaused(paused: Boolean) {
        isPaused.set(paused)
    }

    fun stop() {
        isRunning.set(false)
        isPaused.set(false)
        runCatching { workerThread?.interrupt() }
        workerThread = null
    }

    fun shutdown() {
        stop()
        releaseModel()
    }

    private fun releaseModel() {
        runCatching { model?.close() }
        model = null
        loadedModelPath = null
    }

    private fun runAudioLoop() {
        val activeModel = model ?: run {
            isRunning.set(false)
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val audioRecord = createAudioRecordSafe(minBuf * 2)
        if (audioRecord == null) {
            isRunning.set(false)
            listener?.onEngineError("Unable to open device microphone.")
            return
        }

        var recognizer: Recognizer? = null
        try {
            recognizer = Recognizer(activeModel, SAMPLE_RATE.toFloat())
            audioRecord.startRecording()

            val buffer = ShortArray(2048)
            var lastMode = currentMode.get()
            var dictationStartMs = System.currentTimeMillis()
            var lastSpeechDetectedMs = 0L
            var hasHeardSpeechInDictation = false
            val accumulatedDictation = StringBuilder()
            var lastPartialText = ""
            var lastWakeTriggerMs = 0L

            while (isRunning.get() && !Thread.currentThread().isInterrupted) {
                val read = audioRecord.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    Thread.sleep(20L)
                    continue
                }

                // While JARVIS is speaking via TTS, drain mic buffer without feeding recognizer
                if (isPaused.get()) {
                    continue
                }

                val modeNow = currentMode.get()
                if (modeNow != lastMode) {
                    // Clean recognizer state reset when switching between wake standby & dictation
                    recognizer.reset()
                    accumulatedDictation.setLength(0)
                    lastPartialText = ""
                    hasHeardSpeechInDictation = false
                    lastSpeechDetectedMs = 0L
                    dictationStartMs = System.currentTimeMillis()
                    lastMode = modeNow
                }

                val rms = computeRms(buffer, read)
                val now = System.currentTimeMillis()
                val isFinalChunk = recognizer.acceptWaveForm(buffer, read)

                if (modeNow == ListenMode.WAKE_PHRASE) {
                    val text = if (isFinalChunk) {
                        extractJsonField(recognizer.result, "text")
                    } else {
                        extractJsonField(recognizer.partialResult, "partial")
                    }

                    if (text.isNotBlank() && now - lastWakeTriggerMs > 2200L) {
                        val match = WakePhraseMatcher.match(text)
                        if (match.matched) {
                            lastWakeTriggerMs = now
                            recognizer.reset()
                            isPaused.set(true)
                            listener?.onWakePhraseDetected(match.trailingCommand)
                        }
                    }
                } else {
                    // COMMAND_DICTATION mode: stream partial dictation live & submit cleanly on silence!
                    if (rms > SPEECH_RMS_THRESHOLD) {
                        lastSpeechDetectedMs = now
                    }

                    if (isFinalChunk) {
                        val segment = extractJsonField(recognizer.result, "text")
                        if (segment.isNotBlank()) {
                            if (accumulatedDictation.isNotEmpty()) accumulatedDictation.append(' ')
                            accumulatedDictation.append(segment)
                            hasHeardSpeechInDictation = true
                            lastSpeechDetectedMs = now
                            lastPartialText = ""
                            listener?.onDictationPartial(accumulatedDictation.toString())
                        }
                    } else {
                        val partial = extractJsonField(recognizer.partialResult, "partial")
                        if (partial.isNotBlank() && partial != lastPartialText) {
                            lastPartialText = partial
                            hasHeardSpeechInDictation = true
                            lastSpeechDetectedMs = now
                            val combined = buildCombinedTranscript(accumulatedDictation.toString(), partial)
                            listener?.onDictationPartial(combined)
                        }
                    }

                    val elapsedTotal = now - dictationStartMs
                    val silenceSinceSpeech = if (lastSpeechDetectedMs > 0L) now - lastSpeechDetectedMs else 0L

                    val doneSpeaking = hasHeardSpeechInDictation && silenceSinceSpeech >= DICTATION_SILENCE_MS
                    val timedOutWithSpeech = hasHeardSpeechInDictation && elapsedTotal >= MAX_DICTATION_MS
                    val timedOutNoSpeech = !hasHeardSpeechInDictation && elapsedTotal >= NO_SPEECH_TIMEOUT_MS

                    if (doneSpeaking || timedOutWithSpeech) {
                        val tail = extractJsonField(recognizer.finalResult, "text")
                        val full = buildCombinedTranscript(
                            accumulatedDictation.toString(),
                            tail.ifBlank { lastPartialText }
                        )
                        recognizer.reset()
                        accumulatedDictation.setLength(0)
                        lastPartialText = ""
                        hasHeardSpeechInDictation = false
                        isPaused.set(true)
                        listener?.onDictationFinal(full)
                    } else if (timedOutNoSpeech) {
                        recognizer.reset()
                        accumulatedDictation.setLength(0)
                        lastPartialText = ""
                        isPaused.set(true)
                        listener?.onDictationFinal("")
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Normal clean shutdown
        } catch (t: Throwable) {
            if (isRunning.get()) {
                listener?.onEngineError("Offline voice error: ${t.message ?: "microphone interrupted"}")
            }
        } finally {
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            runCatching { recognizer?.close() }
            isRunning.set(false)
        }
    }

    private fun createAudioRecordSafe(bufferSizeBytes: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            try {
                val rec = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: SecurityException) {
                return null
            } catch (_: Throwable) {
                // try fallback audio source
            }
        }
        return null
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val SPEECH_RMS_THRESHOLD = 420.0
        private const val DICTATION_SILENCE_MS = 1450L
        private const val MAX_DICTATION_MS = 14000L
        private const val NO_SPEECH_TIMEOUT_MS = 8500L

        internal fun computeRms(buffer: ShortArray, count: Int): Double {
            if (count <= 0) return 0.0
            var sum = 0.0
            for (i in 0 until count) {
                val v = buffer[i].toDouble()
                sum += v * v
            }
            return sqrt(sum / count)
        }

        internal fun extractJsonField(jsonText: String?, field: String): String {
            if (jsonText.isNullOrBlank()) return ""
            return runCatching {
                JSONObject(jsonText).optString(field, "").trim()
            }.getOrDefault("")
        }

        internal fun buildCombinedTranscript(committed: String, tail: String): String {
            val c = committed.trim()
            val t = tail.trim()
            return when {
                c.isEmpty() -> t
                t.isEmpty() -> c
                c.endsWith(t, ignoreCase = true) -> c
                else -> "$c $t"
            }
        }
    }
}
