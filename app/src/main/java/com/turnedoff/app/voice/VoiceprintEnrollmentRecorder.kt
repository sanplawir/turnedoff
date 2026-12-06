package com.turnedoff.app.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Records a single prompted enrollment phrase via [SharedAudioInputManager] so enrollment
 * NEVER collides with background "Jarvis Assemble" or the Conversation mic.
 */
class VoiceprintEnrollmentRecorder(
    private val audioInputManager: SharedAudioInputManager
) {
    private val stopRequested = AtomicBoolean(false)

    fun requestStopEarly() {
        stopRequested.set(true)
    }

    suspend fun recordPhrase(
        maxDurationMs: Long = 4200L,
        onMicLevel: (Float) -> Unit
    ): Result<FloatArray> = withContext(Dispatchers.IO) {
        stopRequested.set(false)
        val acquired = audioInputManager.acquire(
            owner = AudioInputOwner.VOICE_ENROLLMENT,
            engineName = "Voiceprint Enrollment",
            onPreempted = { stopRequested.set(true) }
        )
        if (acquired.isFailure) {
            return@withContext Result.failure(
                acquired.exceptionOrNull() ?: SecurityException("Microphone permission required.")
            )
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val recorder = openAudioRecordSafe(minBuf * 2)
        if (recorder == null) {
            val err = "Microphone is busy or unavailable for voiceprint enrollment."
            audioInputManager.reportError(AudioInputOwner.VOICE_ENROLLMENT, err)
            return@withContext Result.failure(IllegalStateException(err))
        }

        val collected = ArrayList<Float>((SAMPLE_RATE * (maxDurationMs / 1000f)).toInt() + 2048)
        val shortBuf = ShortArray(1024)
        try {
            recorder.startRecording()
            val startMs = System.currentTimeMillis()
            var lastEmitMs = 0L

            while (isActive && !stopRequested.get()) {
                val elapsed = System.currentTimeMillis() - startMs
                if (elapsed >= maxDurationMs) break

                val read = recorder.read(shortBuf, 0, shortBuf.size)
                if (read <= 0) {
                    Thread.sleep(10L)
                    continue
                }

                var sumSq = 0.0
                for (i in 0 until read) {
                    val f = shortBuf[i] / 32768.0f
                    collected.add(f)
                    sumSq += shortBuf[i].toDouble() * shortBuf[i].toDouble()
                }
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 70L) {
                    lastEmitMs = now
                    val rms = sqrt(sumSq / read)
                    onMicLevel((rms / 2200.0).toFloat().coerceIn(0f, 1f))
                }
            }
            onMicLevel(0f)
            val result = FloatArray(collected.size) { i -> collected[i] }
            Result.success(result)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val err = "Enrollment recording failed: ${t.message ?: t.javaClass.simpleName}"
            audioInputManager.reportError(AudioInputOwner.VOICE_ENROLLMENT, err)
            Result.failure(t)
        } finally {
            try {
                recorder.stop()
            } catch (t: Throwable) {
                JarvisLog.e("SPEAKER_VERIFY", "recorder.stop threw during enrollment cleanup", t)
            }
            try {
                recorder.release()
            } catch (t: Throwable) {
                JarvisLog.e("SPEAKER_VERIFY", "recorder.release threw during enrollment cleanup", t)
            }
            audioInputManager.release(AudioInputOwner.VOICE_ENROLLMENT, resumeBackground = true)
        }
    }

    private fun openAudioRecordSafe(bufferBytes: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
                rec.release()
            } catch (se: SecurityException) {
                JarvisLog.e("SPEAKER_VERIFY", "RECORD_AUDIO permission missing for enrollment AudioRecord", se)
                return null
            } catch (t: Throwable) {
                JarvisLog.w("SPEAKER_VERIFY", "AudioRecord source=$src unavailable", t)
            }
        }
        return null
    }

    companion object {
        private const val SAMPLE_RATE = 16000
    }
}
