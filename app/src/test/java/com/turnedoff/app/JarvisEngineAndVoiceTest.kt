package com.turnedoff.app

import com.turnedoff.app.ai.LocalDeterministicSolver
import com.turnedoff.app.ai.OnDeviceLlmEngine
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.sync.BroadKnowledgeFetcher
import com.turnedoff.app.voice.JarvisSpeaker
import com.turnedoff.app.voice.OfflineVoiceModelManager
import com.turnedoff.app.voice.VoskOfflineVoiceEngine
import com.turnedoff.app.voice.WakePhraseMatcher
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisEngineAndVoiceTest {

    @Test
    fun solvesMathExpressionsAndGreetingsDeterministically() {
        val add = LocalDeterministicSolver.trySolve("1 + 1")
        assertNotNull(add)
        assertTrue(add!!.answer.endsWith("= 2"))

        val complex = LocalDeterministicSolver.trySolve("What is (25 * 4) / 2?")
        assertNotNull(complex)
        assertTrue(complex!!.answer.endsWith("= 50"))

        val spokenMath = LocalDeterministicSolver.trySolve("Jarvis calculate 12 times 8")
        assertNotNull(spokenMath)
        assertTrue(spokenMath!!.answer.endsWith("= 96"))

        val pct = LocalDeterministicSolver.trySolve("what is 15% of 200")
        assertNotNull(pct)
        assertTrue(pct!!.answer.endsWith("= 30"))

        val root = LocalDeterministicSolver.trySolve("sqrt(144)")
        assertNotNull(root)
        assertTrue(root!!.answer.endsWith("= 12"))

        val greeting = LocalDeterministicSolver.trySolve("Hello Jarvis!")
        assertNotNull(greeting)
        assertTrue(greeting!!.answer.contains("JARVIS"))

        val time = LocalDeterministicSolver.trySolve("What time is it?")
        assertNotNull(time)
        assertTrue(time!!.answer.contains("currently"))

        assertNull(LocalDeterministicSolver.trySolve("Explain photosynthesis in plants"))
    }

    @Test
    fun matchesJarvisAssembleWakePhraseAndTrailingCommands() {
        assertTrue(WakePhraseMatcher.match("Jarvis Assemble").matched)
        assertTrue(WakePhraseMatcher.match("hey jarvis, assemble!").matched)
        assertTrue(WakePhraseMatcher.match("Jarvis a simple").matched)
        assertFalse(WakePhraseMatcher.match("hello world how are you").matched)

        val withCmd = WakePhraseMatcher.match("Jarvis assemble what is 25 times 4")
        assertTrue(withCmd.matched)
        assertEquals("what is 25 times 4", withCmd.trailingCommand)
    }

    @Test
    fun parsesWikipediaAndDuckDuckGoBroadKnowledge() {
        val wikiSearchJson = """
            {"query":{"search":[{"title":"Black hole"},{"title":"Event horizon"}]}}
        """.trimIndent()
        val titles = BroadKnowledgeFetcher.parseWikipediaSearchTitles(wikiSearchJson)
        assertEquals(listOf("Black hole", "Event horizon"), titles)

        val wikiSummaryJson = """
            {
              "title": "Black hole",
              "description": "Region of spacetime where gravity prevents anything from escaping",
              "extract": "A black hole is a massive astrophysical object whose gravitational field is so strong that nothing, not even light, can escape it.",
              "content_urls": {"desktop": {"page": "https://en.wikipedia.org/wiki/Black_hole"}}
            }
        """.trimIndent()
        val wikiArticle = BroadKnowledgeFetcher.parseWikipediaSummary(wikiSummaryJson, FeedCategory.SCIENCE, 1700000000000L)
        assertNotNull(wikiArticle)
        assertEquals("Black hole", wikiArticle!!.title)
        assertEquals("Wikipedia", wikiArticle.sourceName)
        assertTrue(wikiArticle.content.contains("gravitational field"))

        val ddgJson = """
            {
              "Heading": "Photosynthesis",
              "AbstractText": "Photosynthesis is a biological process used by plants to convert light energy into chemical energy.",
              "AbstractSource": "Wikipedia",
              "AbstractURL": "https://en.wikipedia.org/wiki/Photosynthesis"
            }
        """.trimIndent()
        val ddgArticle = BroadKnowledgeFetcher.parseDuckDuckGoJson(ddgJson, "photosynthesis", FeedCategory.SCIENCE, 1700000000000L)
        assertNotNull(ddgArticle)
        assertEquals("Photosynthesis", ddgArticle!!.title)
        assertTrue(ddgArticle.content.contains("chemical energy"))
    }

    @Test
    fun splitsSubtitlesAndCleansSpeechText() {
        val cleaned = OnDeviceLlmEngine.cleanForSpeech("• **Solar flares** increased [1] today [2].")
        assertFalse(cleaned.contains("[1]"))
        assertFalse(cleaned.contains("*"))
        assertTrue(cleaned.contains("Solar flares"))

        val chunks = JarvisSpeaker.splitIntoSubtitles("Hello there! JARVIS is ready. How can I help you today?")
        assertEquals(3, chunks.size)

        assertTrue(OnDeviceLlmEngine.isRealtimeOrBreakingQuery("What is the weather today?"))
        assertFalse(OnDeviceLlmEngine.isRealtimeOrBreakingQuery("Explain how DNA replication works"))

        // Off-topic Wikipedia candidates must fail strict relevance check
        val offTopic = BroadKnowledgeFetcher.parseWikipediaSummary(
            """{"title":"Traffic light","extract":"A traffic light is a signaling device positioned at road intersections to control flows of traffic."}""",
            FeedCategory.WORLD,
            1700000000000L
        )!!
        assertFalse(
            BroadKnowledgeFetcher.isRelevantToTerms(
                offTopic,
                listOf("gravity", "bend", "light")
            )
        )
    }

    @Test
    fun parsesVoskJsonAndCombinesOfflineDictationCleanly() {
        assertEquals("jarvis assemble", VoskOfflineVoiceEngine.extractJsonField("""{"partial":"jarvis assemble"}""", "partial"))
        assertEquals("what is twenty five times four", VoskOfflineVoiceEngine.extractJsonField("""{"text":"what is twenty five times four"}""", "text"))
        assertEquals("", VoskOfflineVoiceEngine.extractJsonField("not-json", "text"))

        assertEquals(
            "explain gravity and light",
            VoskOfflineVoiceEngine.buildCombinedTranscript("explain gravity", "and light")
        )
        assertEquals(
            "hello jarvis",
            VoskOfflineVoiceEngine.buildCombinedTranscript("hello jarvis", "hello jarvis")
        )

        val silence = ShortArray(256) { 0 }
        val loud = ShortArray(256) { 1200 }
        assertEquals(0.0, VoskOfflineVoiceEngine.computeRms(silence, silence.size), 0.01)
        assertTrue(VoskOfflineVoiceEngine.computeRms(loud, loud.size) > 1000.0)
    }

    @Test
    fun blocksZipSlipWhenExtractingVoicePack() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "turnedoff_zipslip_${System.nanoTime()}").apply { mkdirs() }
        val evilZip = File(tempDir, "evil.zip")
        val outDir = File(tempDir, "out").apply { mkdirs() }
        try {
            ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
                zos.putNextEntry(ZipEntry("../../evil.txt"))
                zos.write("blocked".toByteArray())
                zos.closeEntry()
            }
            var threwSecurity = false
            try {
                OfflineVoiceModelManager.unzipSafely(evilZip, outDir)
            } catch (_: SecurityException) {
                threwSecurity = true
            }
            assertTrue("Expected Zip-Slip traversal to throw SecurityException", threwSecurity)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
