package com.turnedoff.app

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.turnedoff.app.voice.AudioInputOwner
import com.turnedoff.app.voice.AudioInputStatus
import com.turnedoff.app.voice.SharedAudioInputManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Bug4SharedAudioMicTest {

    @Test
    fun rejectsMicAcquireWhenRecordAudioPermissionMissingAndLogsVisibleError() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)

        val audioMgr = SharedAudioInputManager(app)
        val res = audioMgr.acquire(AudioInputOwner.CONVERSATION_MIC, "Conversation") {}
        assertTrue(res.isFailure)
        assertEquals(AudioInputStatus.ERROR, audioMgr.snapshot.value.status)
        assertEquals(AudioInputOwner.NONE, audioMgr.currentOwner())
        assertNotNull(audioMgr.snapshot.value.errorMessage)
        assertTrue(audioMgr.snapshot.value.errorMessage!!.contains("RECORD_AUDIO"))

        val errLogs = ShadowLog.getLogsForTag("JarvisPipeline")
            .filter { it.type >= android.util.Log.ERROR }
            .map { it.msg }
        assertTrue(errLogs.any { it.contains("state=ERROR") && it.contains("CONVERSATION_MIC") })
    }

    @Test
    fun enforcesSingleMicrophoneOwnerPreemptsBackgroundSynchronouslyAndResumesAfter() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        val audioMgr = SharedAudioInputManager(app)
        var bgActive = false
        var bgPreemptedCount = 0
        var bgResumedCount = 0

        audioMgr.registerBackgroundResumeHandler {
            bgResumedCount++
            bgActive = true
        }

        // 1. Background wake listener acquires the mic
        val bgAcquire = audioMgr.acquire(AudioInputOwner.BACKGROUND_WAKE, "Neural Wake") {
            bgActive = false
            bgPreemptedCount++
        }
        assertTrue(bgAcquire.isSuccess)
        bgActive = true
        assertEquals(AudioInputOwner.BACKGROUND_WAKE, audioMgr.currentOwner())
        assertEquals(AudioInputStatus.LISTENING, audioMgr.snapshot.value.status)

        // 2. Conversation tab mic button tapped -> MUST synchronously stop background BEFORE starting
        var bgWasStoppedBeforeConvStarted = false
        val convAcquire = audioMgr.acquire(AudioInputOwner.CONVERSATION_MIC, "Conversation") {}
        bgWasStoppedBeforeConvStarted = !bgActive
        assertTrue(convAcquire.isSuccess)
        assertTrue("Background listener must be stopped before Conversation mic opens", bgWasStoppedBeforeConvStarted)
        assertEquals(1, bgPreemptedCount)
        assertEquals(AudioInputOwner.CONVERSATION_MIC, audioMgr.currentOwner())
        assertEquals(AudioInputStatus.LISTENING, audioMgr.snapshot.value.status)

        // 3. Conversation finishes and releases -> background wake resumes automatically
        audioMgr.release(AudioInputOwner.CONVERSATION_MIC, resumeBackground = true)
        assertEquals(AudioInputStatus.IDLE, audioMgr.snapshot.value.status)
        assertEquals(1, bgResumedCount)
        assertTrue(bgActive)

        // 4. Recognizer init failure surfaces visible error and logs state=ERROR
        assertTrue(audioMgr.acquire(AudioInputOwner.CONVERSATION_MIC, "Conversation") {}.isSuccess)
        audioMgr.reportError(AudioInputOwner.CONVERSATION_MIC, "Voice model not loaded")
        assertEquals(AudioInputStatus.ERROR, audioMgr.snapshot.value.status)
        assertEquals("Voice model not loaded", audioMgr.snapshot.value.errorMessage)
        assertFalse(audioMgr.currentOwner() == AudioInputOwner.CONVERSATION_MIC)

        val logs = ShadowLog.getLogsForTag("JarvisPipeline").map { it.msg }
        assertTrue(logs.any { it.contains("state=LISTENING") && it.contains("BACKGROUND_WAKE") })
        assertTrue(logs.any { it.contains("Preempting previous mic owner=BACKGROUND_WAKE for new owner=CONVERSATION_MIC") })
        assertTrue(logs.any { it.contains("state=IDLE") && it.contains("CONVERSATION_MIC") })
        assertTrue(logs.any { it.contains("state=ERROR") && it.contains("Voice model not loaded") })
    }

    @Test
    fun supportsWarmOfflineHandoffBetweenBackgroundWakeAndConversationMicAndClearsErrors() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        val audioMgr = SharedAudioInputManager(app)
        var bgPreempted = 0
        var bgResumed = 0
        audioMgr.registerBackgroundResumeHandler { bgResumed++ }

        assertTrue(
            audioMgr.acquire(
                owner = AudioInputOwner.BACKGROUND_WAKE,
                engineName = "Neural Zipformer2 Wake",
                usesSharedOfflineEngine = true
            ) { bgPreempted++ }.isSuccess
        )

        // Warm handoff to CONVERSATION_MIC must NOT tear down the shared offline engine, while still resuming background later
        assertTrue(
            audioMgr.acquire(
                owner = AudioInputOwner.CONVERSATION_MIC,
                engineName = "Neural Zipformer2",
                usesSharedOfflineEngine = true
            ) {}.isSuccess
        )
        assertEquals(0, bgPreempted)
        assertEquals(AudioInputOwner.CONVERSATION_MIC, audioMgr.currentOwner())

        audioMgr.release(AudioInputOwner.CONVERSATION_MIC, resumeBackground = true)
        assertEquals(1, bgResumed)

        audioMgr.reportError(AudioInputOwner.CONVERSATION_MIC, "No offline voice pack installed")
        assertEquals(AudioInputStatus.ERROR, audioMgr.snapshot.value.status)
        audioMgr.clearError()
        assertEquals(AudioInputStatus.IDLE, audioMgr.snapshot.value.status)
    }
}
