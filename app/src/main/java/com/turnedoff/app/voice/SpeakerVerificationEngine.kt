package com.turnedoff.app.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.turnedoff.app.security.UrlSecurityValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sqrt

enum class VoiceprintSensitivity(
    val displayName: String,
    val threshold: Float,
    val description: String
) {
    STRICT("Strict", 0.72f, "Lowest false accepts; requires a strong voice match."),
    BALANCED("Balanced", 0.62f, "Recommended balance between owner acceptance and stranger rejection."),
    RELAXED("Relaxed", 0.52f, "More forgiving in noisy rooms or from across the table.");

    companion object {
        fun fromName(name: String?): VoiceprintSensitivity =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: BALANCED
    }
}

enum class VoiceprintDecision {
    ACCEPTED,
    REJECTED,
    TOO_SHORT,
    UNENROLLED,
    MODEL_MISSING,
    ERROR
}

data class VoiceprintVerificationResult(
    val accepted: Boolean,
    val decision: VoiceprintDecision,
    val similarityScore: Float,
    val threshold: Float,
    val durationSeconds: Float,
    val inputRms: Float,
    val detail: String
)

data class VoiceprintAttemptLog(
    val timestamp: Long,
    val similarityScore: Float,
    val threshold: Float,
    val decision: VoiceprintDecision,
    val durationSeconds: Float,
    val inputRms: Float,
    val stage: String
)

data class VoiceprintDebugState(
    val isModelInstalled: Boolean = false,
    val isEnrolled: Boolean = false,
    val enrolledPhraseCount: Int = 0,
    val enrolledAt: Long = 0L,
    val currentThreshold: Float = VoiceprintSensitivity.BALANCED.threshold,
    val lastScore: Float? = null,
    val lastDecision: VoiceprintDecision? = null,
    val lastDurationSeconds: Float = 0f,
    val lastInputRms: Float = 0f,
    val lastStage: String = "",
    val recentAttempts: List<VoiceprintAttemptLog> = emptyList()
)

data class EnrollmentClipCheck(
    val valid: Boolean,
    val reason: String,
    val durationSeconds: Float,
    val rms: Float
)

/**
 * 100% On-Device Neural Speaker Verification Engine powered by Sherpa-ONNX
 * (`SpeakerEmbeddingExtractor` with WeSpeaker ResNet34-LM ~25.3 MB ONNX).
 *
 * Uses L2-normalized neural speaker embeddings + cosine similarity ONLY — NEVER volume,
 * amplitude, energy, or VAD level — so similarity remains high for the owner at any volume
 * and low for other speakers even when they speak loudly.
 */
class SpeakerVerificationEngine(
    private val context: Context,
    private val store: EncryptedVoiceprintStore,
    private val modelDir: File = File(context.applicationContext.filesDir, "speaker_model"),
    internal var customEmbeddingExtractor: ((FloatArray) -> FloatArray?)? = null
) {
    private val lock = Any()
    @Volatile
    private var extractor: SpeakerEmbeddingExtractor? = null
    @Volatile
    private var loadedModelPath: String? = null
    @Volatile
    private var cachedOwnerProfile: OwnerVoiceprint? = store.loadProfile()

    private val _debugState = MutableStateFlow(buildInitialDebugState())
    val debugState: StateFlow<VoiceprintDebugState> = _debugState.asStateFlow()

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun buildInitialDebugState(): VoiceprintDebugState {
        val profile = cachedOwnerProfile
        return VoiceprintDebugState(
            isModelInstalled = isSpeakerModelInstalled(),
            isEnrolled = profile != null,
            enrolledPhraseCount = profile?.phraseCount ?: 0,
            enrolledAt = profile?.enrolledAt ?: 0L,
            currentThreshold = VoiceprintSensitivity.BALANCED.threshold
        )
    }

    fun getSpeakerModelFile(): File = File(modelDir, SPEAKER_MODEL_FILE_NAME)

    fun isSpeakerModelInstalled(): Boolean {
        val f = getSpeakerModelFile()
        return f.exists() && f.isFile && f.length() > 5_000_000L
    }

    fun isOwnerEnrolled(): Boolean = cachedOwnerProfile != null || store.hasProfile()

    fun refreshState(sensitivity: VoiceprintSensitivity) {
        cachedOwnerProfile = store.loadProfile()
        val p = cachedOwnerProfile
        _debugState.value = _debugState.value.copy(
            isModelInstalled = isSpeakerModelInstalled(),
            isEnrolled = p != null,
            enrolledPhraseCount = p?.phraseCount ?: 0,
            enrolledAt = p?.enrolledAt ?: 0L,
            currentThreshold = sensitivity.threshold
        )
    }

    fun saveEnrolledProfile(embeddings: List<FloatArray>, sensitivity: VoiceprintSensitivity): Result<OwnerVoiceprint> {
        if (embeddings.size < REQUIRED_ENROLLMENT_PHRASES) {
            return Result.failure(IllegalArgumentException("Need $REQUIRED_ENROLLMENT_PHRASES phrases to build a reliable voiceprint."))
        }
        val averaged = averageEmbeddings(embeddings)
            ?: return Result.failure(IllegalStateException("Could not compute normalized voiceprint from captured embeddings."))

        val saved = store.saveProfile(
            embedding = averaged,
            phraseCount = embeddings.size,
            modelId = SPEAKER_MODEL_ID
        )
        if (!saved) {
            return Result.failure(IllegalStateException("Failed to encrypt and save voiceprint in Android Keystore."))
        }
        val loaded = store.loadProfile()
            ?: OwnerVoiceprint(averaged, embeddings.size, SPEAKER_MODEL_ID, System.currentTimeMillis())
        cachedOwnerProfile = loaded
        refreshState(sensitivity)
        return Result.success(loaded)
    }

    fun deleteOwnerProfile(sensitivity: VoiceprintSensitivity) {
        store.deleteProfile()
        cachedOwnerProfile = null
        refreshState(sensitivity)
    }

    fun computeEmbedding(samples16k: FloatArray): FloatArray? {
        if (samples16k.size < MIN_VERIFICATION_SAMPLES) return null
        val custom = customEmbeddingExtractor
        if (custom != null) {
            return custom(samples16k)?.let { l2Normalize(it) }
        }

        val activeExtractor = ensureExtractor() ?: return null
        return try {
            val stream = activeExtractor.createStream()
            try {
                stream.acceptWaveform(samples16k, SAMPLE_RATE)
                stream.inputFinished()
                if (!activeExtractor.isReady(stream)) {
                    JarvisLog.w("SPEAKER_VERIFY", "Extractor stream not ready (samples=${samples16k.size})")
                    return null
                }
                val raw = activeExtractor.compute(stream)
                l2Normalize(raw)
            } finally {
                stream.release()
            }
        } catch (t: Throwable) {
            JarvisLog.e("SPEAKER_VERIFY", "Speaker embedding computation failed", t)
            null
        }
    }

    /**
     * Verifies an utterance against the encrypted owner voiceprint using cosine similarity.
     * Drops unverified audio silently (caller must NOT pass rejected audio to ASR/intent execution).
     */
    fun verifyUtterance(
        samples16k: FloatArray,
        sensitivity: VoiceprintSensitivity,
        stage: String = "COMMAND"
    ): VoiceprintVerificationResult {
        val durationSec = samples16k.size.toFloat() / SAMPLE_RATE.toFloat()
        val rms = computeRms(samples16k)
        val threshold = sensitivity.threshold

        val profile = cachedOwnerProfile ?: store.loadProfile()?.also { cachedOwnerProfile = it }
        if (profile == null) {
            return recordResult(
                VoiceprintVerificationResult(
                    accepted = true,
                    decision = VoiceprintDecision.UNENROLLED,
                    similarityScore = 0f,
                    threshold = threshold,
                    durationSeconds = durationSec,
                    inputRms = rms,
                    detail = "No owner voiceprint enrolled."
                ),
                stage = stage
            )
        }

        if (customEmbeddingExtractor == null && !isSpeakerModelInstalled()) {
            return recordResult(
                VoiceprintVerificationResult(
                    accepted = false,
                    decision = VoiceprintDecision.MODEL_MISSING,
                    similarityScore = 0f,
                    threshold = threshold,
                    durationSeconds = durationSec,
                    inputRms = rms,
                    detail = "Speaker verification model is not installed."
                ),
                stage = stage
            )
        }

        if (samples16k.size < MIN_VERIFICATION_SAMPLES) {
            return recordResult(
                VoiceprintVerificationResult(
                    accepted = false,
                    decision = VoiceprintDecision.TOO_SHORT,
                    similarityScore = 0f,
                    threshold = threshold,
                    durationSeconds = durationSec,
                    inputRms = rms,
                    detail = "Utterance too short (${String.format("%.2f", durationSec)}s < ${MIN_VERIFICATION_SECONDS}s)."
                ),
                stage = stage
            )
        }

        val embedding = computeEmbedding(samples16k)
        if (embedding == null || embedding.size != profile.embedding.size) {
            return recordResult(
                VoiceprintVerificationResult(
                    accepted = false,
                    decision = VoiceprintDecision.ERROR,
                    similarityScore = 0f,
                    threshold = threshold,
                    durationSeconds = durationSec,
                    inputRms = rms,
                    detail = "Could not extract valid speaker embedding."
                ),
                stage = stage
            )
        }

        val score = cosineSimilarity(embedding, profile.embedding)
        val accepted = score >= threshold
        val decision = if (accepted) VoiceprintDecision.ACCEPTED else VoiceprintDecision.REJECTED
        val detail = if (accepted) {
            "Owner voice verified (similarity=${String.format("%.3f", score)} >= $threshold)."
        } else {
            "Unverified speaker dropped silently (similarity=${String.format("%.3f", score)} < $threshold)."
        }

        return recordResult(
            VoiceprintVerificationResult(
                accepted = accepted,
                decision = decision,
                similarityScore = score,
                threshold = threshold,
                durationSeconds = durationSec,
                inputRms = rms,
                detail = detail
            ),
            stage = stage
        )
    }

    private fun recordResult(
        result: VoiceprintVerificationResult,
        stage: String
    ): VoiceprintVerificationResult {
        JarvisLog.d(
            "SPEAKER_VERIFY",
            "stage=$stage decision=${result.decision} score=${String.format("%.4f", result.similarityScore)} threshold=${result.threshold} durationSec=${String.format("%.2f", result.durationSeconds)} rms=${String.format("%.4f", result.inputRms)}"
        )
        val attempt = VoiceprintAttemptLog(
            timestamp = System.currentTimeMillis(),
            similarityScore = result.similarityScore,
            threshold = result.threshold,
            decision = result.decision,
            durationSeconds = result.durationSeconds,
            inputRms = result.inputRms,
            stage = stage
        )
        val prev = _debugState.value
        _debugState.value = prev.copy(
            isModelInstalled = isSpeakerModelInstalled(),
            isEnrolled = cachedOwnerProfile != null,
            currentThreshold = result.threshold,
            lastScore = result.similarityScore,
            lastDecision = result.decision,
            lastDurationSeconds = result.durationSeconds,
            lastInputRms = result.inputRms,
            lastStage = stage,
            recentAttempts = (listOf(attempt) + prev.recentAttempts).take(10)
        )
        return result
    }

    private fun ensureExtractor(): SpeakerEmbeddingExtractor? {
        val modelFile = getSpeakerModelFile()
        if (!modelFile.exists() || !modelFile.canRead()) return null
        val existing = extractor
        if (existing != null && loadedModelPath == modelFile.absolutePath) return existing

        synchronized(lock) {
            val recheck = extractor
            if (recheck != null && loadedModelPath == modelFile.absolutePath) return recheck
            try {
                extractor?.release()
            } catch (t: Throwable) {
                JarvisLog.e("SPEAKER_VERIFY", "Error releasing previous SpeakerEmbeddingExtractor", t)
            }
            extractor = null
            loadedModelPath = null

            return try {
                val cfg = SpeakerEmbeddingExtractorConfig(
                    model = modelFile.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                )
                val created = SpeakerEmbeddingExtractor(null, cfg)
                extractor = created
                loadedModelPath = modelFile.absolutePath
                JarvisLog.d("SPEAKER_VERIFY", "Initialized Sherpa-ONNX SpeakerEmbeddingExtractor (dim=${created.dim()})")
                created
            } catch (t: Throwable) {
                JarvisLog.e("SPEAKER_VERIFY", "Failed to initialize SpeakerEmbeddingExtractor", t)
                null
            }
        }
    }

    suspend fun downloadSpeakerModel(
        onProgress: (Float, String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val validation = UrlSecurityValidator.validateHttpsUrl(SPEAKER_MODEL_URL)
            if (!validation.isValid) {
                return@withContext Result.failure(SecurityException(validation.error ?: "Invalid HTTPS URL"))
            }
            modelDir.mkdirs()
            val target = getSpeakerModelFile()
            val temp = File(modelDir, "$SPEAKER_MODEL_FILE_NAME.part")
            if (temp.exists()) temp.delete()

            onProgress(0.02f, "Connecting to download WeSpeaker ResNet34-LM (~25.3 MB)...")
            val req = Request.Builder()
                .url(SPEAKER_MODEL_URL)
                .header("User-Agent", "turnedoff-android/1.9")
                .build()

            downloadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Download failed (HTTP ${resp.code})"))
                }
                val body = resp.body ?: return@withContext Result.failure(IllegalStateException("Empty response body"))
                val total = body.contentLength().coerceAtLeast(1L)
                var readTotal = 0L
                val buf = ByteArray(16 * 1024)
                FileOutputStream(temp).use { fos ->
                    body.byteStream().use { ins ->
                        while (true) {
                            if (!isActive) throw CancellationException("Cancelled")
                            val n = ins.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            readTotal += n
                            val pct = (readTotal.toFloat() / total.toFloat()).coerceIn(0.02f, 0.98f)
                            val mbDone = String.format("%.1f", readTotal / (1024f * 1024f))
                            val mbTotal = String.format("%.1f", total / (1024f * 1024f))
                            onProgress(pct, "Downloading Speaker Model: $mbDone / $mbTotal MB")
                        }
                    }
                }
            }

            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                return@withContext Result.failure(IllegalStateException("Could not finalize speaker model file."))
            }
            onProgress(1f, "Neural Speaker Verification Model ready!")
            _debugState.value = _debugState.value.copy(isModelInstalled = true)
            JarvisLog.d("SPEAKER_VERIFY", "Downloaded speaker model to ${target.absolutePath} (${target.length()} bytes)")
            Result.success(target)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            JarvisLog.e("SPEAKER_VERIFY", "Speaker model download failed", t)
            Result.failure(t)
        }
    }

    fun release() {
        synchronized(lock) {
            try {
                extractor?.release()
            } catch (t: Throwable) {
                JarvisLog.e("SPEAKER_VERIFY", "Error releasing SpeakerEmbeddingExtractor", t)
            }
            extractor = null
            loadedModelPath = null
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val MIN_VERIFICATION_SECONDS = 1.5f
        const val MIN_VERIFICATION_SAMPLES = 24_000 // 1.5s @ 16 kHz
        const val REQUIRED_ENROLLMENT_PHRASES = 8
        const val SPEAKER_MODEL_ID = "wespeaker_en_voxceleb_resnet34_LM"
        const val SPEAKER_MODEL_FILE_NAME = "wespeaker_en_voxceleb_resnet34_LM.onnx"
        const val SPEAKER_MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/wespeaker_en_voxceleb_resnet34_LM.onnx"

        val ENROLLMENT_PROMPTS: List<String> = listOf(
            "Jarvis assemble, good morning.",
            "What is the weather like today?",
            "Set a timer for five minutes.",
            "Open settings and check battery.",
            "Play my favorite music right now.",
            "Turn on the flashlight please.",
            "Find my steam app note and open it.",
            "Jarvis assemble, stand by."
        )

        fun l2Normalize(vec: FloatArray): FloatArray? {
            if (vec.isEmpty()) return null
            var sumSq = 0.0
            for (v in vec) sumSq += v.toDouble() * v.toDouble()
            val norm = sqrt(sumSq)
            if (!norm.isFinite() || norm < 1e-8) return null
            return FloatArray(vec.size) { i -> (vec[i] / norm).toFloat() }
        }

        fun averageEmbeddings(embeddings: List<FloatArray>): FloatArray? {
            if (embeddings.isEmpty()) return null
            val dim = embeddings.first().size
            if (dim == 0 || embeddings.any { it.size != dim }) return null
            val sum = DoubleArray(dim)
            for (emb in embeddings) {
                val normed = l2Normalize(emb) ?: return null
                for (i in 0 until dim) {
                    sum[i] += normed[i].toDouble()
                }
            }
            val mean = FloatArray(dim) { i -> (sum[i] / embeddings.size).toFloat() }
            return l2Normalize(mean)
        }

        /**
         * Pure cosine similarity between two neural speaker embeddings.
         * Invariant to volume/amplitude scaling.
         */
        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.isEmpty() || a.size != b.size) return 0f
            var dot = 0.0
            var normA = 0.0
            var normB = 0.0
            for (i in a.indices) {
                val x = a[i].toDouble()
                val y = b[i].toDouble()
                dot += x * y
                normA += x * x
                normB += y * y
            }
            val denom = sqrt(normA) * sqrt(normB)
            if (!denom.isFinite() || denom < 1e-8) return 0f
            return (dot / denom).toFloat().coerceIn(-1f, 1f)
        }

        fun computeRms(samples: FloatArray): Float {
            if (samples.isEmpty()) return 0f
            var sumSq = 0.0
            for (s in samples) sumSq += s.toDouble() * s.toDouble()
            return sqrt(sumSq / samples.size).toFloat()
        }

        /**
         * Quality check used ONLY during enrollment (rejects too-short, too-quiet, or severely noisy/clipped clips).
         * NEVER used as the speaker verification identity check!
         */
        fun validateEnrollmentClip(samples16k: FloatArray): EnrollmentClipCheck {
            val dur = samples16k.size.toFloat() / SAMPLE_RATE.toFloat()
            val rms = computeRms(samples16k)
            if (samples16k.size < MIN_VERIFICATION_SAMPLES) {
                return EnrollmentClipCheck(
                    valid = false,
                    reason = "Recording too short (${String.format("%.1f", dur)}s). Speak the full phrase (at least 1.5 seconds).",
                    durationSeconds = dur,
                    rms = rms
                )
            }
            if (rms < 0.008f) {
                return EnrollmentClipCheck(
                    valid = false,
                    reason = "Recording too quiet. Hold the phone closer and speak at a normal volume.",
                    durationSeconds = dur,
                    rms = rms
                )
            }

            // Check clipping & steady broadband noise floor (ratio of peak frame RMS to quietest frame RMS)
            val frameSize = 1600 // 100ms
            var clippedCount = 0
            for (s in samples16k) {
                if (abs(s) >= 0.98f) clippedCount++
            }
            if (clippedCount.toFloat() / samples16k.size.toFloat() > 0.08f) {
                return EnrollmentClipCheck(
                    valid = false,
                    reason = "Audio is distorted/clipped. Move slightly back from the mic and try again.",
                    durationSeconds = dur,
                    rms = rms
                )
            }

            val frameRmsList = mutableListOf<Float>()
            var offset = 0
            while (offset + frameSize <= samples16k.size) {
                var sq = 0.0
                for (i in offset until offset + frameSize) {
                    val v = samples16k[i].toDouble()
                    sq += v * v
                }
                frameRmsList += sqrt(sq / frameSize).toFloat()
                offset += frameSize
            }
            if (frameRmsList.size >= 4) {
                val sorted = frameRmsList.sorted()
                val noiseFloor = sorted[(sorted.size * 0.15f).toInt().coerceIn(0, sorted.lastIndex)]
                val speechPeak = sorted[(sorted.size * 0.85f).toInt().coerceIn(0, sorted.lastIndex)]
                if (noiseFloor > 0.18f && speechPeak / noiseFloor.coerceAtLeast(1e-4f) < 1.25f) {
                    return EnrollmentClipCheck(
                        valid = false,
                        reason = "Background noise is too loud. Move to a quieter spot and record again.",
                        durationSeconds = dur,
                        rms = rms
                    )
                }
            }

            return EnrollmentClipCheck(
                valid = true,
                reason = "Clear recording (${String.format("%.1f", dur)}s).",
                durationSeconds = dur,
                rms = rms
            )
        }
    }
}
