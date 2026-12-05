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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * 100% offline streaming speech engine powered by embedded Vosk + Android AudioRecord.
 *
 * Key architecture fixes in v1.3.0:
 * - Loads the 41 MB Vosk acoustic Model strictly on a background thread (never blocks Main Thread).
 * - Uses Vosk Grammar Mode during WAKE_PHRASE standby so "Jarvis Assemble" triggers reliably
 *   offline even with accents or quiet voices, while switching instantly to a full-vocabulary
 *   Recognizer for COMMAND_DICTATION.
 * - Exposes real-time mic RMS level (0..1) so the floating orb & UI animate from live audio.
 * - Supports forceFinishDictation() so tapping "Done" submits spoken text immediately.
 */
class VoskOfflineVoiceEngine(
    private val context: Context
) {
    enum class ListenMode {
        WAKE_PHRASE,
        COMMAND_DICTATION
    }

    interface Listener {
        fun onEngineReady(mode: ListenMode) = Unit
        fun onMicLevel(level: Float) = Unit
        fun onWakePhraseDetected(trailingCommand: String)
        fun onDictationPartial(partialText: String)
        fun onDictationFinal(finalText: String)
        fun onEngineError(message: String)
    }

    private val lock = Any()
    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val forceSubmitFlag = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val currentMode = AtomicReference(ListenMode.WAKE_PHRASE)
    private val activeListener = AtomicReference<Listener?>(null)

    @Volatile
    private var model: Model? = null
    @Volatile
    private var loadedModelPath: String? = null
    @Volatile
    private var workerThread: Thread? = null

    fun start(modelPath: String, mode: ListenMode, listener: Listener): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            listener.onEngineError("Microphone permission is required.")
            return false
        }

        synchronized(lock) {
            activeListener.set(listener)
            currentMode.set(mode)
            forceSubmitFlag.set(false)
            isPaused.set(false)
            sessionGeneration.incrementAndGet()

            if (isRunning.get() && workerThread?.isAlive == true && loadedModelPath == modelPath) {
                // Already streaming AudioRecord on background thread — seamlessly switch mode & listener!
                listener.onEngineReady(mode)
                return true
            }

            stopAndJoinLocked()
            isRunning.set(true)
            val thread = Thread({ runAudioLoop(modelPath) }, "jarvis-vosk-audio")
            workerThread = thread
            thread.start()
            return true
        }
    }

    fun setPaused(paused: Boolean) {
        isPaused.set(paused)
    }

    fun forceFinishDictation() {
        forceSubmitFlag.set(true)
    }

    fun stop() {
        synchronized(lock) {
            stopAndJoinLocked()
        }
    }

    fun shutdown() {
        synchronized(lock) {
            stopAndJoinLocked()
            releaseModelLocked()
        }
    }

    private fun stopAndJoinLocked() {
        isRunning.set(false)
        isPaused.set(false)
        forceSubmitFlag.set(false)
        val t = workerThread
        workerThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.interrupt() }
            runCatching { t.join(900L) }
        }
    }

    private fun releaseModelLocked() {
        runCatching { model?.close() }
        model = null
        loadedModelPath = null
    }

    private fun ensureModelLoadedOnWorker(modelPath: String): Model? {
        val existing = model
        if (existing != null && loadedModelPath == modelPath) return existing
        synchronized(lock) {
            releaseModelLocked()
            return try {
                val created = Model(modelPath)
                model = created
                loadedModelPath = modelPath
                created
            } catch (_: Throwable) {
                model = null
                loadedModelPath = null
                null
            }
        }
    }

    private fun runAudioLoop(modelPath: String) {
        val activeModel = ensureModelLoadedOnWorker(modelPath)
        if (activeModel == null) {
            isRunning.set(false)
            activeListener.get()?.onEngineError("Offline voice pack failed to load. Reinstall it in the JARVIS tab.")
            return
        }
        if (!isRunning.get()) return

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val audioRecord = createAudioRecordSafe(minBuf * 2)
        if (audioRecord == null) {
            isRunning.set(false)
            activeListener.get()?.onEngineError("Microphone is busy or unavailable.")
            return
        }

        var wakeRecognizer: Recognizer? = null
        var dictationRecognizer: Recognizer? = null

        try {
            // Dedicated grammar-constrained recognizer for ultra-accurate offline "Jarvis Assemble" detection!
            wakeRecognizer = runCatching {
                Recognizer(activeModel, SAMPLE_RATE.toFloat(), WakePhraseMatcher.VOSK_WAKE_GRAMMAR_JSON)
            }.getOrElse {
                Recognizer(activeModel, SAMPLE_RATE.toFloat())
            }
            // Dedicated full-vocabulary recognizer for free-form offline question dictation!
            dictationRecognizer = Recognizer(activeModel, SAMPLE_RATE.toFloat())

            audioRecord.startRecording()
            activeListener.get()?.onEngineReady(currentMode.get())

            val buffer = ShortArray(2048)
            var lastMode = currentMode.get()
            var lastGeneration = sessionGeneration.get()
            var dictationStartMs = System.currentTimeMillis()
            var lastSpeechDetectedMs = 0L
            var hasHeardSpeechInDictation = false
            val accumulatedDictation = StringBuilder()
            var lastPartialText = ""
            var lastWakeTriggerMs = 0L
            var lastLevelEmitMs = 0L

            while (isRunning.get() && !Thread.currentThread().isInterrupted) {
                val read = audioRecord.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    Thread.sleep(20L)
                    continue
                }

                // While JARVIS speaks via TTS, drain mic buffer so JARVIS never hears himself
                if (isPaused.get()) {
                    if (lastLevelEmitMs == 0L || System.currentTimeMillis() - lastLevelEmitMs > 180L) {
                        lastLevelEmitMs = System.currentTimeMillis()
                        activeListener.get()?.onMicLevel(0f)
                    }
                    continue
                }

                val now = System.currentTimeMillis()
                val rms = computeRms(buffer, read)
                if (now - lastLevelEmitMs >= 90L) {
                    lastLevelEmitMs = now
                    val normLevel = (rms / 2400.0).toFloat().coerceIn(0f, 1f)
                    activeListener.get()?.onMicLevel(normLevel)
                }

                val modeNow = currentMode.get()
                val genNow = sessionGeneration.get()
                if (modeNow != lastMode || genNow != lastGeneration) {
                    wakeRecognizer.reset()
                    dictationRecognizer.reset()
                    accumulatedDictation.setLength(0)
                    lastPartialText = ""
                    hasHeardSpeechInDictation = false
                    lastSpeechDetectedMs = 0L
                    dictationStartMs = now
                    forceSubmitFlag.set(false)
                    lastMode = modeNow
                    lastGeneration = genNow
                    activeListener.get()?.onEngineReady(modeNow)
                }

                if (modeNow == ListenMode.WAKE_PHRASE) {
                    val isFinal = wakeRecognizer.acceptWaveForm(buffer, read)
                    val text = if (isFinal) {
                        extractJsonField(wakeRecognizer.result, "text")
                    } else {
                        extractJsonField(wakeRecognizer.partialResult, "partial")
                    }

                    if (text.isNotBlank() && now - lastWakeTriggerMs > 2000L) {
                        val match = WakePhraseMatcher.match(text)
                        if (match.matched) {
                            lastWakeTriggerMs = now
                            wakeRecognizer.reset()
                            dictationRecognizer.reset()
                            isPaused.set(true)
                            activeListener.get()?.onWakePhraseDetected(match.trailingCommand)
                        }
                    }
                } else {
                    // COMMAND_DICTATION mode: full-vocabulary real-time offline dictation
                    val isFinal = dictationRecognizer.acceptWaveForm(buffer, read)

                    if (isFinal) {
                        val segment = extractJsonField(dictationRecognizer.result, "text")
                        if (segment.isNotBlank()) {
                            if (accumulatedDictation.isNotEmpty()) accumulatedDictation.append(' ')
                            accumulatedDictation.append(segment)
                            hasHeardSpeechInDictation = true
                            lastSpeechDetectedMs = now
                            lastPartialText = ""
                            activeListener.get()?.onDictationPartial(accumulatedDictation.toString())
                        }
                    } else {
                        val partial = extractJsonField(dictationRecognizer.partialResult, "partial")
                        if (partial.isNotBlank() && partial != lastPartialText) {
                            lastPartialText = partial
                            hasHeardSpeechInDictation = true
                            lastSpeechDetectedMs = now
                            val combined = buildCombinedTranscript(accumulatedDictation.toString(), partial)
                            activeListener.get()?.onDictationPartial(combined)
                        } else if (hasHeardSpeechInDictation && rms > SPEECH_RMS_THRESHOLD) {
                            lastSpeechDetectedMs = now
                        }
                    }

                    val elapsedTotal = now - dictationStartMs
                    val silenceSinceSpeech = if (lastSpeechDetectedMs > 0L) now - lastSpeechDetectedMs else 0L
                    val forcedSubmit = forceSubmitFlag.getAndSet(false)

                    val doneSpeaking = hasHeardSpeechInDictation && silenceSinceSpeech >= DICTATION_SILENCE_MS
                    val timedOutWithSpeech = hasHeardSpeechInDictation && elapsedTotal >= MAX_DICTATION_MS
                    val timedOutNoSpeech = !hasHeardSpeechInDictation && elapsedTotal >= NO_SPEECH_TIMEOUT_MS

                    if (forcedSubmit || doneSpeaking || timedOutWithSpeech) {
                        val tail = extractJsonField(dictationRecognizer.finalResult, "text")
                        val full = buildCombinedTranscript(
                            accumulatedDictation.toString(),
                            tail.ifBlank { lastPartialText }
                        )
                        dictationRecognizer.reset()
                        accumulatedDictation.setLength(0)
                        lastPartialText = ""
                        hasHeardSpeechInDictation = false
                        isPaused.set(true)
                        activeListener.get()?.onDictationFinal(full)
                    } else if (timedOutNoSpeech) {
                        dictationRecognizer.reset()
                        accumulatedDictation.setLength(0)
                        lastPartialText = ""
                        isPaused.set(true)
                        activeListener.get()?.onDictationFinal("")
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Clean thread termination
        } catch (t: Throwable) {
            if (isRunning.get()) {
                activeListener.get()?.onEngineError("Offline voice error: ${t.message ?: "microphone interrupted"}")
            }
        } finally {
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            runCatching { wakeRecognizer?.close() }
            runCatching { dictationRecognizer?.close() }
            isRunning.set(false)
        }
    }

    private fun createAudioRecordSafe(bufferSizeBytes: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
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
                // try next audio source
            }
        }
        return null
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val SPEECH_RMS_THRESHOLD = 350.0
        private const val DICTATION_SILENCE_MS = 1600L
        private const val MAX_DICTATION_MS = 16000L
        private const val NO_SPEECH_TIMEOUT_MS = 9500L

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
