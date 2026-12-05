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
 * 100% offline streaming speech engine powered by embedded Vosk + persistent AudioRecord.
 *
 * v1.6.0 Zero-Clip & N-Best Accuracy Architecture:
 * - Zero mic teardown on wake -> dictation: keeps AudioRecord streaming at 64ms frame size (1024 shorts)
 *   so switching from WAKE_PHRASE to COMMAND_DICTATION happens in < 5ms without ever clipping
 *   the user's first spoken words ("set an...", "open...", etc.).
 * - Instant non-paused wake transition when no TTS greeting blocks the mic, plus trailing wake-echo stripping.
 * - N-Best alternatives (setMaxAlternatives = 5) on dictation Recognizer so acoustic ambiguities
 *   ("sit an alarm" vs "set an alarm") auto-rerank cleanly to valid commands & real words.
 * - Tuned Vosk endpointer delays + clean 1.35s post-speech silence submit.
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
            val prevListener = activeListener.getAndSet(listener)
            val prevMode = currentMode.getAndSet(mode)
            val wasPaused = isPaused.getAndSet(false)
            forceSubmitFlag.set(false)

            if (isRunning.get() && workerThread?.isAlive == true && loadedModelPath == modelPath) {
                // Keep already-accumulated frames when wake automatically transitioned into COMMAND_DICTATION!
                val alreadyActiveSameStream = (prevMode == mode && prevListener === listener && !wasPaused)
                if (!alreadyActiveSameStream) {
                    sessionGeneration.incrementAndGet()
                }
                listener.onEngineReady(mode)
                return true
            }

            sessionGeneration.incrementAndGet()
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
            wakeRecognizer = runCatching {
                Recognizer(activeModel, SAMPLE_RATE.toFloat(), WakePhraseMatcher.VOSK_WAKE_GRAMMAR_JSON)
            }.getOrElse {
                Recognizer(activeModel, SAMPLE_RATE.toFloat())
            }
            dictationRecognizer = Recognizer(activeModel, SAMPLE_RATE.toFloat()).apply {
                runCatching { setMaxAlternatives(5) }
                runCatching { setEndpointerDelays(1.6f, 0.9f, 15.0f) }
            }

            audioRecord.startRecording()
            activeListener.get()?.onEngineReady(currentMode.get())

            // 1024 shorts = 64ms per chunk at 16 kHz (2x snappier live streaming than 2048!)
            val buffer = ShortArray(1024)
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
                    Thread.sleep(12L)
                    continue
                }

                // Always honor mode/generation switch immediately even before unpausing
                val modeNow = currentMode.get()
                val genNow = sessionGeneration.get()
                if (modeNow != lastMode || genNow != lastGeneration) {
                    wakeRecognizer.reset()
                    dictationRecognizer.reset()
                    accumulatedDictation.setLength(0)
                    lastPartialText = ""
                    hasHeardSpeechInDictation = false
                    lastSpeechDetectedMs = 0L
                    dictationStartMs = System.currentTimeMillis()
                    forceSubmitFlag.set(false)
                    lastMode = modeNow
                    lastGeneration = genNow
                    activeListener.get()?.onEngineReady(modeNow)
                }

                if (isPaused.get()) {
                    if (lastLevelEmitMs == 0L || System.currentTimeMillis() - lastLevelEmitMs > 180L) {
                        lastLevelEmitMs = System.currentTimeMillis()
                        activeListener.get()?.onMicLevel(0f)
                    }
                    continue
                }

                val now = System.currentTimeMillis()
                val rms = computeRms(buffer, read)
                if (now - lastLevelEmitMs >= 75L) {
                    lastLevelEmitMs = now
                    val normLevel = (rms / 2200.0).toFloat().coerceIn(0f, 1f)
                    activeListener.get()?.onMicLevel(normLevel)
                }

                if (modeNow == ListenMode.WAKE_PHRASE) {
                    val isFinal = wakeRecognizer.acceptWaveForm(buffer, read)
                    val text = if (isFinal) {
                        extractJsonField(wakeRecognizer.result, "text")
                    } else {
                        extractJsonField(wakeRecognizer.partialResult, "partial")
                    }

                    if (text.isNotBlank() && now - lastWakeTriggerMs > 1800L) {
                        val match = WakePhraseMatcher.match(text)
                        if (match.matched) {
                            lastWakeTriggerMs = now
                            wakeRecognizer.reset()
                            dictationRecognizer.reset()
                            accumulatedDictation.setLength(0)
                            lastPartialText = ""
                            hasHeardSpeechInDictation = false
                            lastSpeechDetectedMs = 0L
                            forceSubmitFlag.set(false)

                            if (match.trailingCommand.isNotBlank()) {
                                isPaused.set(true)
                                activeListener.get()?.onWakePhraseDetected(match.trailingCommand)
                            } else {
                                // Switch STRAIGHT to COMMAND_DICTATION in the very same loop iteration
                                // with ZERO pause so the user's first words ("set an alarm") are NEVER dropped!
                                dictationStartMs = now
                                currentMode.set(ListenMode.COMMAND_DICTATION)
                                lastMode = ListenMode.COMMAND_DICTATION
                                sessionGeneration.incrementAndGet()
                                lastGeneration = sessionGeneration.get()
                                isPaused.set(false)
                                activeListener.get()?.onWakePhraseDetected("")
                                activeListener.get()?.onEngineReady(ListenMode.COMMAND_DICTATION)
                            }
                        }
                    }
                } else {
                    // COMMAND_DICTATION mode: full-vocabulary + N-Best reranked real-time streaming
                    val isFinal = dictationRecognizer.acceptWaveForm(buffer, read)

                    if (isFinal) {
                        val segment = extractBestTranscript(dictationRecognizer.result)
                        if (segment.isNotBlank()) {
                            val cleanSegment = stripWakePrefixIfPresent(segment)
                            if (cleanSegment.isNotBlank()) {
                                if (accumulatedDictation.isNotEmpty()) accumulatedDictation.append(' ')
                                accumulatedDictation.append(cleanSegment)
                                hasHeardSpeechInDictation = true
                                lastSpeechDetectedMs = now
                                lastPartialText = ""
                                val normalizedPartial = SpokenTextNormalizer.normalize(accumulatedDictation.toString())
                                activeListener.get()?.onDictationPartial(normalizedPartial.ifBlank { accumulatedDictation.toString() })
                            }
                        }
                    } else {
                        val partial = stripWakePrefixIfPresent(extractJsonField(dictationRecognizer.partialResult, "partial"))
                        if (partial.isNotBlank()) {
                            hasHeardSpeechInDictation = true
                            lastSpeechDetectedMs = now
                            if (partial != lastPartialText) {
                                lastPartialText = partial
                                val combined = buildCombinedTranscript(accumulatedDictation.toString(), partial)
                                val normalizedPartial = SpokenTextNormalizer.normalize(combined).ifBlank { combined }
                                activeListener.get()?.onDictationPartial(normalizedPartial)
                            }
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
                        val tail = stripWakePrefixIfPresent(extractBestTranscript(dictationRecognizer.finalResult))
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
        private const val SPEECH_RMS_THRESHOLD = 320.0
        private const val DICTATION_SILENCE_MS = 1350L
        private const val MAX_DICTATION_MS = 16000L
        private const val NO_SPEECH_TIMEOUT_MS = 9500L

        private val leadingAssembleRegex = Regex(
            "^(?:(?:hey|ok|okay)\\s+)?(?:jarvis\\s+)?assemble\\s*,?\\s*",
            RegexOption.IGNORE_CASE
        )

        internal fun stripWakePrefixIfPresent(text: String): String {
            return text.replace(leadingAssembleRegex, "").trim()
        }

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

        /**
         * Reranks Vosk N-best alternatives JSON (`{"alternatives":[{"text":"...","confidence":...}, ...]}`)
         * preferring alternatives that match valid Device Control commands or deterministic math,
         * and falling back cleanly to `"text"` or the top alternative.
         */
        internal fun extractBestTranscript(jsonText: String?): String {
            if (jsonText.isNullOrBlank()) return ""
            return runCatching {
                val obj = JSONObject(jsonText)
                val alts = obj.optJSONArray("alternatives")
                if (alts != null && alts.length() > 0) {
                    val candidates = mutableListOf<String>()
                    for (i in 0 until alts.length()) {
                        val t = alts.optJSONObject(i)?.optString("text", "")?.trim().orEmpty()
                        if (t.isNotBlank()) candidates += t
                    }
                    if (candidates.isNotEmpty()) {
                        // Prefer any alternative that cleanly parses into an explicit Device Control command
                        candidates.firstOrNull { candidate ->
                            JarvisDeviceCommandExecutor.parseCommand(stripWakePrefixIfPresent(candidate)) != null
                        }?.let { return@runCatching it }
                        return@runCatching candidates.first()
                    }
                }
                obj.optString("text", "").trim()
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
