package com.turnedoff.app

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.turnedoff.app.voice.EncryptedVoiceprintStore
import com.turnedoff.app.voice.NeuralOfflineVoiceEngine
import com.turnedoff.app.voice.SpeakerVerificationEngine
import com.turnedoff.app.voice.VoiceprintDecision
import com.turnedoff.app.voice.VoiceprintSensitivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeakerVerificationTest {

    private fun testAesStore(file: File): EncryptedVoiceprintStore {
        val key = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")
        return EncryptedVoiceprintStore(
            storageFile = file,
            encryptor = { plain ->
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.ENCRYPT_MODE, key)
                val iv = c.iv
                val ct = c.doFinal(plain)
                ByteArray(iv.size + ct.size).apply {
                    System.arraycopy(iv, 0, this, 0, iv.size)
                    System.arraycopy(ct, 0, this, iv.size, ct.size)
                }
            },
            decryptor = { raw ->
                val iv = raw.copyOfRange(0, 12)
                val ct = raw.copyOfRange(12, raw.size)
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                c.doFinal(ct)
            }
        )
    }

    private fun sineWave(durationSec: Float, freqHz: Float, amplitude: Float): FloatArray {
        val n = (16000 * durationSec).toInt()
        return FloatArray(n) { i -> (sin(2.0 * Math.PI * freqHz * i / 16000.0) * amplitude).toFloat() }
    }

    @Test
    fun enrollsEightPhrasesEncryptsOnDiskAndVerifiesVolumeInvariantCosineSimilarity() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File(System.getProperty("java.io.tmpdir"), "vp_enc_${System.nanoTime()}.enc")
        try {
            val store = testAesStore(file)
            // Deterministic test embedding extractor that maps spectral characteristics (NOT loudness!)
            val ownerVec = floatArrayOf(0.8f, 0.5f, 0.2f, 0.1f)
            val otherVec = floatArrayOf(-0.2f, 0.1f, 0.9f, -0.4f)

            val engine = SpeakerVerificationEngine(
                context = app,
                store = store,
                customEmbeddingExtractor = { samples ->
                    // Distinguish by zero-crossing rate (pitch/spectral trait), strictly independent of amplitude!
                    var zc = 0
                    for (i in 1 until samples.size) {
                        if ((samples[i - 1] >= 0f) != (samples[i] >= 0f)) zc++
                    }
                    if (zc < 2000) ownerVec.copyOf() else otherVec.copyOf()
                }
            )

            // 8 enrollment embeddings averaged & encrypted
            val eightEmbeddings = List(8) { idx ->
                floatArrayOf(0.8f + idx * 0.002f, 0.5f, 0.2f, 0.1f)
            }
            val saved = engine.saveEnrolledProfile(eightEmbeddings, VoiceprintSensitivity.BALANCED)
            assertTrue(saved.isSuccess)
            assertTrue(file.exists())

            // Verify ciphertext on disk is actually encrypted (no plaintext JSON)
            val diskRaw = file.readText(Charsets.ISO_8859_1)
            assertFalse("Voiceprint must be encrypted on disk", diskRaw.contains("embedding"))
            assertNotNull(store.loadProfile())

            // 1. Quiet owner voice (low amplitude 0.05) -> MUST be ACCEPTED with high score!
            val quietOwner = sineWave(durationSec = 2.0f, freqHz = 220f, amplitude = 0.05f)
            val quietRes = engine.verifyUtterance(quietOwner, VoiceprintSensitivity.BALANCED, stage = "WAKE")
            assertTrue("Quiet owner should be accepted, got ${quietRes.similarityScore}", quietRes.accepted)
            assertEquals(VoiceprintDecision.ACCEPTED, quietRes.decision)
            assertTrue(quietRes.similarityScore > 0.95f)

            // 2. Loud stranger voice (high amplitude 0.90) -> MUST be REJECTED despite being 18x louder!
            val loudOther = sineWave(durationSec = 2.0f, freqHz = 1200f, amplitude = 0.90f)
            val otherRes = engine.verifyUtterance(loudOther, VoiceprintSensitivity.BALANCED, stage = "COMMAND")
            assertFalse("Loud stranger MUST be rejected", otherRes.accepted)
            assertEquals(VoiceprintDecision.REJECTED, otherRes.decision)
            assertTrue(otherRes.similarityScore < 0.30f)
            assertTrue(otherRes.inputRms > quietRes.inputRms * 10f)

            // 3. Too-short clip (< 1.5s) -> rejected as TOO_SHORT until buffered with wake audio
            val shortClip = sineWave(durationSec = 0.7f, freqHz = 220f, amplitude = 0.2f)
            val shortRes = engine.verifyUtterance(shortClip, VoiceprintSensitivity.BALANCED, stage = "COMMAND")
            assertFalse(shortRes.accepted)
            assertEquals(VoiceprintDecision.TOO_SHORT, shortRes.decision)

            // Buffering wake phrase (1.2s) + short command (0.7s) -> 1.9s -> ACCEPTED!
            val wakeClip = sineWave(durationSec = 1.2f, freqHz = 220f, amplitude = 0.2f)
            val combined = NeuralOfflineVoiceEngine.combineWakeAndCommandAudio(wakeClip, shortClip)
            assertTrue(combined.size >= SpeakerVerificationEngine.MIN_VERIFICATION_SAMPLES)
            val combinedRes = engine.verifyUtterance(combined, VoiceprintSensitivity.BALANCED, stage = "COMMAND")
            assertTrue(combinedRes.accepted)

            // Debug state & log lines populated
            assertEquals(VoiceprintDecision.ACCEPTED, engine.debugState.value.lastDecision)
            assertTrue(engine.debugState.value.recentAttempts.size >= 4)
            val logs = ShadowLog.getLogsForTag("JarvisPipeline").map { it.msg }
            assertTrue(logs.any { it.contains("[SPEAKER_VERIFY]") && it.contains("decision=REJECTED") })
            assertTrue(logs.any { it.contains("[SPEAKER_VERIFY]") && it.contains("decision=ACCEPTED") })

            // Delete voiceprint wipes profile cleanly
            engine.deleteOwnerProfile(VoiceprintSensitivity.BALANCED)
            assertFalse(engine.isOwnerEnrolled())
            assertNull(store.loadProfile())
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsTooShortTooQuietAndClippedEnrollmentClips() {
        val tooShort = sineWave(0.8f, 250f, 0.2f)
        assertFalse(SpeakerVerificationEngine.validateEnrollmentClip(tooShort).valid)

        val tooQuiet = sineWave(2.0f, 250f, 0.002f)
        assertFalse(SpeakerVerificationEngine.validateEnrollmentClip(tooQuiet).valid)

        val clipped = FloatArray(32_000) { if (it % 2 == 0) 1.0f else -1.0f }
        assertFalse(SpeakerVerificationEngine.validateEnrollmentClip(clipped).valid)

        val clean = sineWave(2.0f, 250f, 0.18f)
        assertTrue(SpeakerVerificationEngine.validateEnrollmentClip(clean).valid)
    }
}
