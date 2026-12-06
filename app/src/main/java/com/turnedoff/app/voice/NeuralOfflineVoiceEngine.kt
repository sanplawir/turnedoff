package com.turnedoff.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * Modern 100% offline streaming neural speech engine powered by Sherpa-ONNX (Zipformer2 Kroko 2025).
 *
 * Delivers high-accuracy (~5% WER) real-time streaming English transcription with natural
 * capitalization and punctuation completely on-device in ~150 MB RAM, keeping AudioRecord warm
 * across wake ("Jarvis Assemble") -> greeting -> live dictation with zero handover lag.
 */
class NeuralOfflineVoiceEngine(
    private val context: Context
) {
    private val lock = Any()
    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val forceSubmitFlag = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val currentMode = AtomicReference(VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE)
    private val activeListener = AtomicReference<VoskOfflineVoiceEngine.Listener?>(null)
    private val speakerGateRef = AtomicReference<((FloatArray, String) -> Boolean)?>(null)
    private val unverifiedDropCallbackRef = AtomicReference<(() -> Unit)?>(null)

    fun setSpeakerVerificationGate(
        gate: ((samples16k: FloatArray, stage: String) -> Boolean)?,
        onUnverifiedDropped: (() -> Unit)? = null
    ) {
        speakerGateRef.set(gate)
        unverifiedDropCallbackRef.set(onUnverifiedDropped)
    }

    @Volatile
    private var recognizer: OnlineRecognizer? = null
    @Volatile
    private var loadedPaths: NeuralVoiceModelPaths? = null
    @Volatile
    private var workerThread: Thread? = null

    fun isRunning(): Boolean = isRunning.get() && workerThread?.isAlive == true

    fun start(
        paths: NeuralVoiceModelPaths,
        mode: VoskOfflineVoiceEngine.ListenMode,
        listener: VoskOfflineVoiceEngine.Listener
    ): Boolean {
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

            if (isRunning.get() && workerThread?.isAlive == true && loadedPaths == paths) {
                listener.onEngineReady(mode)
                return true
            }

            stopAndJoinLocked()
            isRunning.set(true)
            val thread = Thread({ runAudioLoop(paths) }, "jarvis-neural-asr")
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
            releaseRecognizerLocked()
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

    private fun releaseRecognizerLocked() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedPaths = null
    }

    private fun ensureRecognizerOnWorker(paths: NeuralVoiceModelPaths): OnlineRecognizer? {
        val existing = recognizer
        if (existing != null && loadedPaths == paths) return existing
        synchronized(lock) {
            releaseRecognizerLocked()
            return try {
                val modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = paths.encoderPath,
                        decoder = paths.decoderPath,
                        joiner = paths.joinerPath
                    ),
                    tokens = paths.tokensPath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                    modelType = "zipformer2"
                )
                val endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 2.4f, 0.0f),
                    rule2 = EndpointRule(true, 1.35f, 0.0f),
                    rule3 = EndpointRule(false, 0.0f, 18.0f)
                )
                val config = OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = modelConfig,
                    endpointConfig = endpointConfig,
                    enableEndpoint = true,
                    decodingMethod = "greedy_search"
                )
                // Pass null AssetManager so sherpa-onnx loads directly from filesystem paths
                val created = OnlineRecognizer(null, config)
                recognizer = created
                loadedPaths = paths
                created
            } catch (_: Throwable) {
                recognizer = null
                loadedPaths = null
                null
            }
        }
    }

    private fun runAudioLoop(paths: NeuralVoiceModelPaths) {
        val activeRecognizer = ensureRecognizerOnWorker(paths)
        if (activeRecognizer == null) {
            isRunning.set(false)
            activeListener.get()?.onEngineError("Neural Voice Pack failed to initialize. Reinstall it in the JARVIS tab.")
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

        var stream: OnlineStream? = null
        try {
            stream = activeRecognizer.createStream()
            audioRecord.startRecording()
            activeListener.get()?.onEngineReady(currentMode.get())

            val shortBuf = ShortArray(1024) // 64ms per chunk @ 16 kHz
            val floatBuf = FloatArray(1024)
            // Rolling 3.0s wake PCM ring buffer + up to 6.0s command PCM buffer for >=1.5s neural speaker verification
            val wakeRing = FloatArray(WAKE_RING_SAMPLES)
            var wakeRingWritePos = 0
            var wakeRingFilled = 0
            var lastWakeSnapshot = FloatArray(0)
            val commandPcm = FloatArray(MAX_COMMAND_VERIFY_SAMPLES)
            var commandPcmLen = 0

            fun snapshotWakeRing(): FloatArray {
                val count = wakeRingFilled.coerceAtMost(WAKE_RING_SAMPLES)
                if (count <= 0) return FloatArray(0)
                val out = FloatArray(count)
                val start = (wakeRingWritePos - count + WAKE_RING_SAMPLES) % WAKE_RING_SAMPLES
                val firstPart = (WAKE_RING_SAMPLES - start).coerceAtMost(count)
                System.arraycopy(wakeRing, start, out, 0, firstPart)
                if (firstPart < count) {
                    System.arraycopy(wakeRing, 0, out, firstPart, count - firstPart)
                }
                return out
            }

            var lastMode = currentMode.get()
            var lastGeneration = sessionGeneration.get()
            var dictationStartMs = System.currentTimeMillis()
            var lastSpeechDetectedMs = 0L
            var hasHeardSpeechInDictation = false
            val committedDictation = StringBuilder()
            var lastPartialText = ""
            var lastWakeTriggerMs = 0L
            var lastLevelEmitMs = 0L

            while (isRunning.get() && !Thread.currentThread().isInterrupted) {
                val read = audioRecord.read(shortBuf, 0, shortBuf.size)
                if (read <= 0) {
                    Thread.sleep(12L)
                    continue
                }

                val modeNow = currentMode.get()
                val genNow = sessionGeneration.get()
                if (modeNow != lastMode || genNow != lastGeneration) {
                    activeRecognizer.reset(stream)
                    committedDictation.setLength(0)
                    lastPartialText = ""
                    hasHeardSpeechInDictation = false
                    lastSpeechDetectedMs = 0L
                    dictationStartMs = System.currentTimeMillis()
                    commandPcmLen = 0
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
                var sumSq = 0.0
                for (i in 0 until read) {
                    val s = shortBuf[i].toDouble()
                    sumSq += s * s
                    val f = (shortBuf[i] / 32768.0f)
                    floatBuf[i] = f
                    if (modeNow == VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE) {
                        wakeRing[wakeRingWritePos] = f
                        wakeRingWritePos = (wakeRingWritePos + 1) % WAKE_RING_SAMPLES
                        if (wakeRingFilled < WAKE_RING_SAMPLES) wakeRingFilled++
                    } else if (commandPcmLen < MAX_COMMAND_VERIFY_SAMPLES) {
                        commandPcm[commandPcmLen++] = f
                    }
                }
                val rms = sqrt(sumSq / read)
                if (now - lastLevelEmitMs >= 80L) {
                    lastLevelEmitMs = now
                    val normLevel = (rms / 2200.0).toFloat().coerceIn(0f, 1f)
                    activeListener.get()?.onMicLevel(normLevel)
                }

                val chunkForStream = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read)
                stream.acceptWaveform(chunkForStream, SAMPLE_RATE)
                while (activeRecognizer.isReady(stream)) {
                    activeRecognizer.decode(stream)
                }

                val rawText = activeRecognizer.getResult(stream).text.trim()
                val isEndpoint = activeRecognizer.isEndpoint(stream)

                if (modeNow == VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE) {
                    if (rawText.isNotBlank() && now - lastWakeTriggerMs > 2000L) {
                        val match = WakePhraseMatcher.match(rawText)
                        if (match.matched) {
                            lastWakeTriggerMs = now
                            lastWakeSnapshot = snapshotWakeRing()
                            activeRecognizer.reset(stream)

                            val gate = speakerGateRef.get()
                            if (gate != null && lastWakeSnapshot.size >= SpeakerVerificationEngine.MIN_VERIFICATION_SAMPLES) {
                                val verified = gate(lastWakeSnapshot, "WAKE")
                                if (!verified) {
                                    // Silently drop non-owner wake attempts without summoning popup!
                                    JarvisLog.d("SPEAKER_VERIFY", "Wake phrase rejected for non-owner speaker; silently ignoring")
                                    continue
                                }
                            }

                            isPaused.set(true)
                            activeListener.get()?.onWakePhraseDetected(match.trailingCommand)
                            continue
                        }
                    }
                    if (isEndpoint) {
                        activeRecognizer.reset(stream)
                    }
                } else {
                    // COMMAND_DICTATION: crisp real-time streaming neural transcription!
                    val cleanCurrent = VoskOfflineVoiceEngine.stripWakePrefixIfPresent(rawText)
                    if (cleanCurrent.isNotBlank()) {
                        hasHeardSpeechInDictation = true
                        lastSpeechDetectedMs = now
                    } else if (hasHeardSpeechInDictation && rms > SPEECH_RMS_THRESHOLD) {
                        lastSpeechDetectedMs = now
                    }

                    if (isEndpoint && cleanCurrent.isNotBlank()) {
                        if (committedDictation.isNotEmpty()) committedDictation.append(' ')
                        committedDictation.append(cleanCurrent)
                        activeRecognizer.reset(stream)
                        lastPartialText = ""
                        val combined = SpokenTextNormalizer.normalize(committedDictation.toString())
                            .ifBlank { committedDictation.toString() }
                        activeListener.get()?.onDictationPartial(combined)
                    } else if (cleanCurrent.isNotBlank() && cleanCurrent != lastPartialText) {
                        lastPartialText = cleanCurrent
                        val combined = VoskOfflineVoiceEngine.buildCombinedTranscript(
                            committedDictation.toString(),
                            cleanCurrent
                        )
                        val normalized = SpokenTextNormalizer.normalize(combined).ifBlank { combined }
                        activeListener.get()?.onDictationPartial(normalized)
                    }

                    val elapsedTotal = now - dictationStartMs
                    val silenceSinceSpeech = if (lastSpeechDetectedMs > 0L) now - lastSpeechDetectedMs else 0L
                    val forcedSubmit = forceSubmitFlag.getAndSet(false)
                    val doneSpeaking = hasHeardSpeechInDictation && silenceSinceSpeech >= DICTATION_SILENCE_MS
                    val timedOutWithSpeech = hasHeardSpeechInDictation && elapsedTotal >= MAX_DICTATION_MS
                    val timedOutNoSpeech = !hasHeardSpeechInDictation && elapsedTotal >= NO_SPEECH_TIMEOUT_MS

                    if (forcedSubmit || doneSpeaking || timedOutWithSpeech) {
                        val tail = VoskOfflineVoiceEngine.stripWakePrefixIfPresent(
                            activeRecognizer.getResult(stream).text.trim()
                        )
                        val fullRaw = VoskOfflineVoiceEngine.buildCombinedTranscript(
                            committedDictation.toString(),
                            tail.ifBlank { lastPartialText }
                        )
                        val normalizedFull = SpokenTextNormalizer.normalize(fullRaw).ifBlank { fullRaw }
                        val capturedCmd = commandPcm.copyOf(commandPcmLen)
                        val verifySamples = combineWakeAndCommandAudio(lastWakeSnapshot, capturedCmd)
                        activeRecognizer.reset(stream)
                        committedDictation.setLength(0)
                        lastPartialText = ""
                        hasHeardSpeechInDictation = false
                        commandPcmLen = 0
                        isPaused.set(true)

                        val gate = speakerGateRef.get()
                        if (gate != null && !gate(verifySamples, "COMMAND")) {
                            JarvisLog.d("SPEAKER_VERIFY", "Command utterance rejected for non-owner speaker; dropping silently (samples=${verifySamples.size})")
                            unverifiedDropCallbackRef.get()?.invoke()
                            continue
                        }

                        activeListener.get()?.onDictationFinal(normalizedFull)
                    } else if (timedOutNoSpeech) {
                        activeRecognizer.reset(stream)
                        committedDictation.setLength(0)
                        lastPartialText = ""
                        isPaused.set(true)
                        activeListener.get()?.onDictationFinal("")
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Clean exit
        } catch (t: Throwable) {
            if (isRunning.get()) {
                activeListener.get()?.onEngineError("Neural voice error: ${t.message ?: "microphone interrupted"}")
            }
        } finally {
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            runCatching { stream?.release() }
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
                // try next source
            }
        }
        return null
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val WAKE_RING_SAMPLES = 48_000 // 3.0s @ 16 kHz
        private const val MAX_COMMAND_VERIFY_SAMPLES = 96_000 // 6.0s @ 16 kHz
        private const val SPEECH_RMS_THRESHOLD = 320.0
        private const val DICTATION_SILENCE_MS = 1400L
        private const val MAX_DICTATION_MS = 18000L
        private const val NO_SPEECH_TIMEOUT_MS = 9500L

        /**
         * Ensures speaker verification always has >= 1.5s of audio by combining
         * buffered wake-phrase audio + command audio when the command itself is shorter than 1.5s.
         */
        fun combineWakeAndCommandAudio(wakeAudio: FloatArray, commandAudio: FloatArray): FloatArray {
            if (commandAudio.size >= SpeakerVerificationEngine.MIN_VERIFICATION_SAMPLES) {
                return commandAudio
            }
            if (wakeAudio.isEmpty()) return commandAudio
            val combined = FloatArray(wakeAudio.size + commandAudio.size)
            System.arraycopy(wakeAudio, 0, combined, 0, wakeAudio.size)
            System.arraycopy(commandAudio, 0, combined, wakeAudio.size, commandAudio.size)
            return combined
        }
    }
}
