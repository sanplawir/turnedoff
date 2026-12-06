package com.turnedoff.app

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.turnedoff.app.ai.OnDeviceLlmEngine
import com.turnedoff.app.ai.QueryIntent
import com.turnedoff.app.ai.RagRetrievalResult
import com.turnedoff.app.voice.JarvisMode
import com.turnedoff.app.voice.JarvisOverlayManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Bug1PopupLifecycleTest {

    @Test
    fun overlayNeverAutoDismissesWithoutFinalAnswerOrErrorButAllowsExplicitUserClose() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = JarvisOverlayManager(
            context = app,
            onOrbTap = {},
            onDoneTap = {},
            onDismissTap = {},
            onOpenAppTap = {}
        )

        // Start a pending thinking session (no answer or error yet)
        manager.markPendingSession()
        manager.show(JarvisMode.THINKING, "Thinking: \"what is gravity?\"", isFinalOutcome = false)
        assertFalse(manager.hasDisplayedFinalOutcome())

        // Premature auto-dismiss MUST be blocked!
        assertFalse(manager.hide(reason = "POST_ANSWER_TIMEOUT", force = false))

        // After displaying a final answer/error, auto-dismiss is allowed
        manager.show(JarvisMode.SPEAKING, "I couldn't generate an answer (model timed out).", isFinalOutcome = true)
        assertTrue(manager.hasDisplayedFinalOutcome())
        assertTrue(manager.hide(reason = "POST_ANSWER_TIMEOUT", force = false))

        // Explicit user close (force = true) always succeeds even without a final answer
        manager.markPendingSession()
        assertTrue(manager.hide(reason = "USER_CLOSE", force = true))

        val logs = ShadowLog.getLogsForTag("JarvisPipeline").map { it.msg }
        assertTrue(logs.any { it.contains("Blocked premature dismiss") })
        assertTrue(logs.any { it.contains("reason=POST_ANSWER_TIMEOUT") })
        assertTrue(logs.any { it.contains("reason=USER_CLOSE") })
    }

    @Test
    fun llmTimeoutExceptionAndEmptyOutputReturnVisibleErrorAndLogIt() = runBlocking {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val fakeModel = File(System.getProperty("java.io.tmpdir"), "fake_qwen_${System.nanoTime()}.task").apply {
            writeText("dummy")
        }
        try {
            val emptyRetrieval = RagRetrievalResult(
                queryTerms = listOf("gravity"),
                scoredArticles = emptyList(),
                isBroadDigest = false,
                detectedCategory = null,
                intent = QueryIntent.DEEP_REASONING,
                hasStrongMatch = false
            )

            // 1. Timeout
            val timeoutEngine = OnDeviceLlmEngine(
                context = app,
                inferenceTimeoutMs = 80L,
                customInferenceRunner = { _, _, _ ->
                    delay(500L)
                    "too late"
                }
            )
            val timeoutRes = timeoutEngine.answerWithRag(
                userQuery = "Explain general relativity",
                retrieval = emptyRetrieval,
                totalCachedArticles = 0,
                lastSyncTimestamp = 0L,
                activeModelPath = fakeModel.absolutePath,
                activeModelName = "Qwen 2.5 0.5B"
            )
            assertTrue("Expected visible error on timeout, got: ${timeoutRes.answer}", timeoutRes.answer.startsWith("I couldn't generate an answer"))

            // 2. Exception
            val errorEngine = OnDeviceLlmEngine(
                context = app,
                inferenceTimeoutMs = 1000L,
                customInferenceRunner = { _, _, _ ->
                    throw IllegalStateException("MediaPipe native OOM simulated")
                }
            )
            val errorRes = errorEngine.answerWithRag(
                userQuery = "Explain general relativity",
                retrieval = emptyRetrieval,
                totalCachedArticles = 0,
                lastSyncTimestamp = 0L,
                activeModelPath = fakeModel.absolutePath,
                activeModelName = "Qwen 2.5 0.5B"
            )
            assertTrue(errorRes.answer.contains("I couldn't generate an answer"))
            assertTrue(errorRes.answer.contains("MediaPipe native OOM simulated"))

            // 3. Empty output
            val blankEngine = OnDeviceLlmEngine(
                context = app,
                inferenceTimeoutMs = 1000L,
                customInferenceRunner = { _, _, _ -> "   " }
            )
            val blankRes = blankEngine.answerWithRag(
                userQuery = "Explain general relativity",
                retrieval = emptyRetrieval,
                totalCachedArticles = 0,
                lastSyncTimestamp = 0L,
                activeModelPath = fakeModel.absolutePath,
                activeModelName = "Qwen 2.5 0.5B"
            )
            assertTrue(blankRes.answer.contains("I couldn't generate an answer"))
            assertTrue(blankRes.answer.contains("empty response"))

            val errorLogs = ShadowLog.getLogsForTag("JarvisPipeline")
                .filter { it.type >= android.util.Log.ERROR }
                .map { it.msg }
            assertTrue("Expected Log.e on timeout/error/empty", errorLogs.size >= 3)
        } finally {
            fakeModel.delete()
        }
    }
}
