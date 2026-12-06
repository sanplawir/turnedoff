package com.turnedoff.app

import com.turnedoff.app.ai.LocalDeterministicSolver
import com.turnedoff.app.ai.ModelManager
import com.turnedoff.app.ai.OnDeviceLlmEngine
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.data.InstalledModel
import com.turnedoff.app.data.MessageRole
import com.turnedoff.app.data.ModelCatalogItem
import com.turnedoff.app.sync.BroadKnowledgeFetcher
import com.turnedoff.app.sync.NewsSyncRepository
import com.turnedoff.app.sync.RssParser
import org.json.JSONArray
import com.turnedoff.app.voice.AppSecurityPolicy
import com.turnedoff.app.voice.AppStep
import com.turnedoff.app.voice.AppUiMemoryStore
import com.turnedoff.app.voice.DeviceCommand
import com.turnedoff.app.voice.JarvisDeviceCommandExecutor
import com.turnedoff.app.voice.JarvisSpeaker
import com.turnedoff.app.voice.MediaAction
import com.turnedoff.app.voice.OfflineVoiceModelManager
import com.turnedoff.app.voice.SpokenTextNormalizer
import com.turnedoff.app.voice.SystemPanel
import com.turnedoff.app.voice.UiNodeSnapshot
import com.turnedoff.app.voice.UiTreeNavigator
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

        // Phonetic variants & Vosk Grammar JSON validation
        assertTrue(WakePhraseMatcher.match("job is a simple").matched)
        assertTrue(WakePhraseMatcher.match("charvis assemble").matched)
        val grammarArray = JSONArray(WakePhraseMatcher.VOSK_WAKE_GRAMMAR_JSON)
        assertTrue(grammarArray.length() >= 5)
        val entries = (0 until grammarArray.length()).map { grammarArray.getString(it) }
        assertTrue(entries.contains("jarvis assemble"))
        assertTrue(entries.contains("[unk]"))
    }

    @Test
    fun autoDetectsValidModelsFiltersNoiseAndProtectsExternalFiles() {
        // Small unrelated .bin (< 50 MB) and .task (< 10 MB) must be ignored outside managed storage
        assertFalse(ModelManager.isValidModelFileNameAndSize("random_firmware.bin", 2L * 1024L * 1024L, isManagedDir = false))
        assertFalse(ModelManager.isValidModelFileNameAndSize("tiny.task", 500_000L, isManagedDir = false))
        assertFalse(ModelManager.isValidModelFileNameAndSize("notes.txt", 100L * 1024L * 1024L, isManagedDir = false))

        // Real LLM sizes pass
        assertTrue(ModelManager.isValidModelFileNameAndSize("Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task", 1500L * 1024L * 1024L, isManagedDir = false))
        assertTrue(ModelManager.isValidModelFileNameAndSize("gemma-2b-it-gpu-int4.bin", 600L * 1024L * 1024L, isManagedDir = false))

        // Managed vs external deduplication & best-model auto-selection
        val managed05b = InstalledModel(
            name = "Qwen 2.5 0.5B",
            filePath = "/app/files/models/Qwen2.5-0.5B-Instruct_q8.task",
            sizeBytes = 520L * 1024L * 1024L,
            addedAt = 1000L,
            isManaged = true,
            sourceLabel = "App Storage"
        )
        val duplicateExternal05b = InstalledModel(
            name = "Qwen 2.5 0.5B (Detected)",
            filePath = "/sdcard/Download/Qwen2.5-0.5B-Instruct_q8.task",
            sizeBytes = 520L * 1024L * 1024L,
            addedAt = 2000L,
            isManaged = false,
            sourceLabel = "Detected in Downloads"
        )
        val external15b = InstalledModel(
            name = "Qwen 2.5 1.5B (Detected)",
            filePath = "/sdcard/Download/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            sizeBytes = 1520L * 1024L * 1024L,
            addedAt = 3000L,
            isManaged = false,
            sourceLabel = "Detected in Downloads"
        )
        val uriOnlyModel = InstalledModel(
            name = "URI Only Model",
            filePath = "content://big.task",
            sizeBytes = 3000L * 1024L * 1024L,
            addedAt = 4000L,
            isManaged = false,
            sourceLabel = "Detected in Downloads",
            contentUri = "content://media/external/downloads/42"
        )

        val deduped = ModelManager.deduplicateModels(listOf(duplicateExternal05b, managed05b, external15b, uriOnlyModel))
        assertEquals(3, deduped.size)
        assertTrue(deduped.any { it.filePath == managed05b.filePath && it.isManaged })
        assertFalse(deduped.any { it.filePath == duplicateExternal05b.filePath })

        // Best auto-activation skips URI-only models and prefers largest directly readable .task (1.5B over 0.5B)
        val best = ModelManager.pickBestModelForAutoActivation(deduped)
        assertNotNull(best)
        assertEquals(external15b.filePath, best!!.filePath)

        // Smart catalog matching recognizes full HuggingFace filename
        val catalog15b = ModelCatalogItem(
            id = "qwen25-1.5b",
            name = "Qwen 2.5 1.5B (Recommended)",
            tier = "Recommended",
            sizeLabel = "~1.5 GB",
            ramRequired = "6 GB+ RAM",
            description = "Test",
            downloadUrl = "https://example.com/model.task",
            fileName = "Qwen2.5-1.5B-Instruct_q8.task"
        )
        assertTrue(ModelManager.matchesCatalogItem(external15b, catalog15b))
        assertFalse(ModelManager.matchesCatalogItem(managed05b, catalog15b))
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

    @Test
    fun autodiscoversFeedsExtractsWebpagesAndNeverCrashesOnHtml() {
        assertEquals("https://example.com/news", NewsSyncRepository.normalizeUserUrl("example.com/news"))
        assertEquals("https://example.com/rss", NewsSyncRepository.normalizeUserUrl("  https://example.com/rss  "))

        val htmlWithFeed = """
            <!doctype html>
            <html>
              <head>
                <title>Tech Dispatch</title>
                <link rel="alternate" type="application/rss+xml" title="Main RSS" href="/feeds/main.xml">
                <link rel="alternate" type="application/atom+xml" href="https://blog.example.org/atom.xml">
                <link rel="alternate" type="application/rss+xml" href="http://insecure.example.org/rss.xml">
              </head>
              <body><p>Welcome to Tech Dispatch, covering offline AI and hardware breakthroughs.</p></body>
            </html>
        """.trimIndent()

        // Parsing HTML as XML safely returns empty inside runCatching (never crashes app)
        val parsedRss = runCatching {
            RssParser.parse(htmlWithFeed, 0L, "Test", FeedCategory.TECH)
        }.getOrDefault(emptyList())
        assertTrue(parsedRss.isEmpty())

        // Autodiscovery resolves relative & absolute HTTPS links and filters insecure HTTP links
        val links = NewsSyncRepository.extractHtmlFeedLinks(htmlWithFeed, "https://techdispatch.example.com/home")
        assertEquals(
            listOf(
                "https://techdispatch.example.com/feeds/main.xml",
                "https://blog.example.org/atom.xml"
            ),
            links
        )

        // Plain HTML webpage without RSS link converts cleanly into an offline vault Article
        val plainHtml = """
            <html>
              <head><title>Quantum Computing Primer</title><style>body{color:red;}</style></head>
              <body>
                <nav>Home | About</nav>
                <article>
                  <h1>Quantum Computing Primer</h1>
                  <p>Quantum computers use qubits that can represent superposition states to solve specialized optimization problems.</p>
                </article>
              </body>
            </html>
        """.trimIndent()
        val pageArticle = NewsSyncRepository.extractWebpageArticle(
            html = plainHtml,
            url = "https://science.example.org/quantum",
            preferredName = "",
            category = FeedCategory.SCIENCE,
            nowMillis = 1700000000000L
        )
        assertNotNull(pageArticle)
        assertEquals("Quantum Computing Primer", pageArticle!!.title)
        assertEquals("science.example.org", pageArticle.sourceName)
        assertTrue(pageArticle.content.contains("qubits"))
        assertFalse(pageArticle.content.contains("color:red"))
    }

    @Test
    fun enforcesStrictTopicIsolationPromptBudgetAndOutputSanitization() {
        val history = listOf(
            ChatMessage(role = MessageRole.USER, content = "How does photosynthesis work in plants?"),
            ChatMessage(role = MessageRole.ASSISTANT, content = "Plants convert sunlight, water, and carbon dioxide into glucose and oxygen.")
        )

        // Switching to a completely different topic MUST NOT inject any previous chat history
        assertFalse(OnDeviceLlmEngine.isFollowUpQuestion("Who invented the airplane?", history[0].content))
        assertFalse(OnDeviceLlmEngine.isFollowUpQuestion("Explain black holes simply", history[0].content))
        val newTopicContext = OnDeviceLlmEngine.buildSingleFollowUpContextIfRelevant("Who invented the airplane?", history)
        assertEquals("", newTopicContext)

        // Genuine follow-up questions MUST attach only the compact single previous context note (never raw User:/JARVIS:)
        assertTrue(OnDeviceLlmEngine.isFollowUpQuestion("Explain more", history[0].content))
        assertTrue(OnDeviceLlmEngine.isFollowUpQuestion("Why does that happen?", history[0].content))
        val followUpContext = OnDeviceLlmEngine.buildSingleFollowUpContextIfRelevant("Why is it important?", history)
        assertTrue(followUpContext.contains("photosynthesis"))
        assertFalse(followUpContext.contains("User:"))
        assertFalse(followUpContext.contains("JARVIS:"))

        // Prompt budget clamp strictly fits inside ekv1280 safety ceiling and preserves current question
        val oversized = "A".repeat(4000)
        val clamped = OnDeviceLlmEngine.clampPromptToSafeBudget(oversized, "What is gravity?")
        assertTrue(clamped.length <= OnDeviceLlmEngine.MAX_PROMPT_CHARS)
        assertTrue(clamped.endsWith("Current question to answer now: What is gravity?"))

        // Output sanitizer strips ChatML tokens and hallucinated next-turn role transcripts
        val messy = "JARVIS: Gravity curves spacetime.<|im_end|>\nUser: Tell me about cats\nJARVIS: Cats are mammals."
        assertEquals("Gravity curves spacetime.", OnDeviceLlmEngine.sanitizeGeneratedAnswer(messy))
    }

    @Test
    fun parsesDeviceControlCommandsAndFuzzyMatchesInstalledApps() {
        assertEquals(DeviceCommand.OpenApp("youtube"), JarvisDeviceCommandExecutor.parseCommand("open youtube"))
        assertEquals(DeviceCommand.OpenApp("youtube"), JarvisDeviceCommandExecutor.parseCommand("Launch You Tube app"))
        assertEquals(
            DeviceCommand.SearchYouTube("lofi hip hop beats"),
            JarvisDeviceCommandExecutor.parseCommand("search lofi hip hop beats on youtube")
        )
        assertEquals(
            DeviceCommand.SearchYouTube("funny cats"),
            JarvisDeviceCommandExecutor.parseCommand("open youtube and search for funny cats")
        )
        assertEquals(
            DeviceCommand.SearchGoogle("offline ai android"),
            JarvisDeviceCommandExecutor.parseCommand("search offline ai android on google")
        )
        assertEquals(
            DeviceCommand.PlayMusic(song = "bohemian rhapsody", artist = null, appHint = "spotify"),
            JarvisDeviceCommandExecutor.parseCommand("play bohemian rhapsody on spotify")
        )
        assertEquals(
            DeviceCommand.SearchMaps("nearest hospital"),
            JarvisDeviceCommandExecutor.parseCommand("navigate to nearest hospital")
        )
        assertEquals(DeviceCommand.Flashlight(true), JarvisDeviceCommandExecutor.parseCommand("turn on flashlight"))
        assertEquals(DeviceCommand.Flashlight(false), JarvisDeviceCommandExecutor.parseCommand("flashlight off"))
        assertEquals(DeviceCommand.SetTimer(300, null), JarvisDeviceCommandExecutor.parseCommand("set a timer for 5 minutes"))
        assertEquals(DeviceCommand.SetAlarm(19, 30, null), JarvisDeviceCommandExecutor.parseCommand("set an alarm for 7:30 pm"))
        assertEquals(DeviceCommand.MediaControl(MediaAction.PAUSE), JarvisDeviceCommandExecutor.parseCommand("pause music"))
        assertEquals(DeviceCommand.OpenSystemPanel(SystemPanel.WIFI), JarvisDeviceCommandExecutor.parseCommand("open wifi settings"))
        assertEquals(DeviceCommand.OpenCamera, JarvisDeviceCommandExecutor.parseCommand("open camera"))

        // Normal conversational questions MUST NOT be mistaken for device commands
        assertNull(JarvisDeviceCommandExecutor.parseCommand("Explain how black holes work"))
        assertNull(JarvisDeviceCommandExecutor.parseCommand("What is 25 times 4?"))
        assertNull(JarvisDeviceCommandExecutor.parseCommand("Why is the sky blue?"))

        // Fuzzy app matching chooses exact "YouTube" over "YouTube Studio"
        val mockInstalled = listOf(
            "com.google.android.apps.youtube.creator" to "YouTube Studio",
            "com.google.android.youtube" to "YouTube",
            "com.spotify.music" to "Spotify"
        )
        val matched = JarvisDeviceCommandExecutor.findBestAppMatch("you tube", mockInstalled)
        assertNotNull(matched)
        assertEquals("com.google.android.youtube", matched!!.first)
    }

    @Test
    fun understandsNaturalHumanSpeechNormalizesSpokenTimesAndParsesLlmActionTags() {
        // Exact real-world phrasing reported by user (both digits and spoken words!)
        assertEquals(
            DeviceCommand.SetAlarm(7, 0, null),
            JarvisDeviceCommandExecutor.parseCommand("set an alarm for 7 in the morning")
        )
        assertEquals(
            DeviceCommand.SetAlarm(7, 0, null),
            JarvisDeviceCommandExecutor.parseCommand("set an alarm for seven in the morning")
        )
        assertEquals(
            DeviceCommand.SetAlarm(6, 30, null),
            JarvisDeviceCommandExecutor.parseCommand("hey jarvis can you wake me up at half past six tomorrow morning")
        )
        assertEquals(
            DeviceCommand.SetAlarm(20, 0, null),
            JarvisDeviceCommandExecutor.parseCommand("could you please put an alarm for eight at night")
        )
        assertEquals(
            DeviceCommand.SetTimer(300, null),
            JarvisDeviceCommandExecutor.parseCommand("can you set a five minute timer")
        )
        assertEquals(
            DeviceCommand.SetTimer(150, null),
            JarvisDeviceCommandExecutor.parseCommand("timer for two minutes and thirty seconds")
        )
        assertEquals(
            DeviceCommand.SearchYouTube("cooking videos"),
            JarvisDeviceCommandExecutor.parseCommand("hey jarvis i wanna watch cooking videos on you tube")
        )
        assertEquals(
            DeviceCommand.OpenApp("youtube"),
            JarvisDeviceCommandExecutor.parseCommand("can you open you tube for me")
        )

        // SpokenTextNormalizer repairs phonetic ASR slips & clock idioms
        assertTrue(SpokenTextNormalizer.normalize("open spot if i").contains("Spotify"))
        assertTrue(SpokenTextNormalizer.normalize("quarter to eight").contains("7:45"))

        // Layer 2 LLM semantic action tag parsing & stripping
        assertEquals(
            DeviceCommand.SetAlarm(7, 0, null),
            JarvisDeviceCommandExecutor.parseLlmActionTag("[[ACTION:SET_ALARM|07:00]]")
        )
        assertEquals(
            DeviceCommand.SearchYouTube("pasta recipes"),
            JarvisDeviceCommandExecutor.parseLlmActionTag("[[ACTION:YOUTUBE_SEARCH|pasta recipes]]")
        )
        assertEquals(
            DeviceCommand.Flashlight(true),
            JarvisDeviceCommandExecutor.parseLlmActionTag("[[ACTION:FLASHLIGHT|ON]]")
        )
        assertEquals("Hello world", JarvisDeviceCommandExecutor.stripActionTags("Hello [[ACTION:CAMERA]] world"))

        // Phonetic verb repair for compact offline Vosk slips & wake-prefix stripping
        assertEquals(
            DeviceCommand.SetAlarm(7, 0, null),
            JarvisDeviceCommandExecutor.parseCommand("sit an alarm for 7 in the morning")
        )
        assertEquals(
            "set an alarm for seven in the morning",
            VoskOfflineVoiceEngine.stripWakePrefixIfPresent("assemble set an alarm for seven in the morning")
        )

        // Guardrails: casual & informational questions NEVER trigger action tag classifier and stray single-bracket tags strip cleanly
        assertFalse(OnDeviceLlmEngine.shouldOfferDeviceActionClassifier("Who directed the historical film?"))
        assertFalse(OnDeviceLlmEngine.shouldOfferDeviceActionClassifier("What is a black hole?"))
        assertFalse(OnDeviceLlmEngine.shouldOfferDeviceActionClassifier("Tell me about World War II"))
        assertFalse(OnDeviceLlmEngine.shouldOfferDeviceActionClassifier("How do planes fly?"))
        assertTrue(OnDeviceLlmEngine.shouldOfferDeviceActionClassifier("Please set an alarm for 7"))
        assertTrue(OnDeviceLlmEngine.shouldOfferDeviceActionClassifier("I need to wake up at 6 30"))
        assertEquals("", JarvisDeviceCommandExecutor.stripActionTags("[ACTION:HISTORICAL_Director]"))
        assertNull(JarvisDeviceCommandExecutor.parseLlmActionTag("[ACTION:HISTORICAL_Director]"))
    }

    @Test
    fun eliminatesBareActionTagGarbagePreservesNormalCommasAndParsesCrossAppCommands() {
        // Bare unbracketed ACTION: leaks reported by user MUST be completely scrubbed
        val leakedOutput = "ACTION:GOOGLE_SEARCH,\nACTION:YOUTUBE_SEARCH,\nACTION:MAPS_SEARCH"
        assertEquals("", JarvisDeviceCommandExecutor.stripActionTags(leakedOutput))
        assertTrue(JarvisDeviceCommandExecutor.containsOnlyActionGarbage(leakedOutput))
        assertEquals("", OnDeviceLlmEngine.sanitizeGeneratedAnswer(leakedOutput))

        // Normal English punctuation & commas in Q&A answers MUST remain 100% intact
        val normalAnswer = "Plants convert sunlight, water, and carbon dioxide into glucose, oxygen, and energy."
        assertEquals(normalAnswer, JarvisDeviceCommandExecutor.stripActionTags(normalAnswer))
        assertFalse(JarvisDeviceCommandExecutor.containsOnlyActionGarbage(normalAnswer))
        assertEquals(normalAnswer, OnDeviceLlmEngine.sanitizeGeneratedAnswer(normalAnswer))

        // Corrupted ACTION: assistant rows in chat history must NOT poison follow-up context
        val poisonedHistory = listOf(
            ChatMessage(role = MessageRole.USER, content = "Open steam app"),
            ChatMessage(role = MessageRole.ASSISTANT, content = leakedOutput)
        )
        val followUpCtx = OnDeviceLlmEngine.buildSingleFollowUpContextIfRelevant("Explain more", poisonedHistory)
        assertFalse(followUpCtx.contains("ACTION:"))
        assertFalse(followUpCtx.contains("GOOGLE_SEARCH"))

        // Cross-app automation command parsing (Notes, Settings, WhatsApp, etc.)
        assertEquals(
            DeviceCommand.AppTask("notes", listOf(AppStep.SearchAndOpen("steam app"))),
            JarvisDeviceCommandExecutor.parseCommand("find in notes app the title \"steam app\" and open it")
        )
        assertEquals(
            DeviceCommand.AppTask("notes", listOf(AppStep.SearchAndOpen("steam app"))),
            JarvisDeviceCommandExecutor.parseCommand("in notes find steam app and open it")
        )
        assertEquals(
            DeviceCommand.AppTask("settings", listOf(AppStep.FindAndTap("battery"))),
            JarvisDeviceCommandExecutor.parseCommand("open settings and tap battery")
        )
        assertEquals(
            DeviceCommand.AppTask("notes", listOf(AppStep.CreateNote("buy milk"))),
            JarvisDeviceCommandExecutor.parseCommand("open notes and write a note saying buy milk")
        )
        assertEquals(
            DeviceCommand.AppTask(null, listOf(AppStep.Scroll(forward = true))),
            JarvisDeviceCommandExecutor.parseCommand("scroll down")
        )
        assertEquals(
            DeviceCommand.AppTask(null, listOf(AppStep.GoBack)),
            JarvisDeviceCommandExecutor.parseCommand("go back")
        )

        // Informational questions about apps MUST remain Q&A (never misrouted as commands)
        assertNull(JarvisDeviceCommandExecutor.parseCommand("How do I find a note in notes app?"))
        assertNull(JarvisDeviceCommandExecutor.parseCommand("What is the notes app used for?"))
    }

    @Test
    fun navigatesUiTreesLearnsAppControlsAndEnforcesSecurityGuardrails() {
        val searchBox = UiNodeSnapshot(
            index = 0,
            packageName = "com.example.notes",
            className = "android.widget.EditText",
            text = "steam app",
            contentDescription = "Search notes",
            viewIdResourceName = "com.example.notes:id/search_query_input",
            isClickable = true,
            isEditable = true,
            isScrollable = false,
            isPassword = false,
            isFocused = true,
            boundsLeft = 20,
            boundsTop = 80,
            boundsRight = 980,
            boundsBottom = 180,
            clickableAncestorIndex = null
        )
        val noteTitleText = UiNodeSnapshot(
            index = 1,
            packageName = "com.example.notes",
            className = "android.widget.TextView",
            text = "steam app",
            contentDescription = "",
            viewIdResourceName = "com.example.notes:id/note_title",
            isClickable = false,
            isEditable = false,
            isScrollable = false,
            isPassword = false,
            isFocused = false,
            boundsLeft = 40,
            boundsTop = 320,
            boundsRight = 900,
            boundsBottom = 420,
            clickableAncestorIndex = 2
        )
        val deleteBtn = UiNodeSnapshot(
            index = 3,
            packageName = "com.example.notes",
            className = "android.widget.Button",
            text = "Delete all notes",
            contentDescription = "Delete all",
            viewIdResourceName = "com.example.notes:id/btn_delete_all",
            isClickable = true,
            isEditable = false,
            isScrollable = false,
            isPassword = false,
            isFocused = false,
            boundsLeft = 40,
            boundsTop = 500,
            boundsRight = 400,
            boundsBottom = 580,
            clickableAncestorIndex = null
        )
        val passwordField = UiNodeSnapshot(
            index = 4,
            packageName = "com.example.notes",
            className = "android.widget.EditText",
            text = "",
            contentDescription = "Master password",
            viewIdResourceName = "com.example.notes:id/password_input",
            isClickable = true,
            isEditable = true,
            isScrollable = false,
            isPassword = true,
            isFocused = false,
            boundsLeft = 40,
            boundsTop = 600,
            boundsRight = 900,
            boundsBottom = 680,
            clickableAncestorIndex = null
        )

        val tree = listOf(searchBox, noteTitleText, deleteBtn, passwordField)

        // Must pick the note card (index 1) and NOT the editable search box (index 0)
        val target = UiTreeNavigator.findBestTargetNode(tree, "steam app", excludeEditables = true)
        assertNotNull(target)
        assertEquals(1, target!!.index)

        // Must pick search box safely
        val foundSearch = UiTreeNavigator.findSearchInput(tree)
        assertNotNull(foundSearch)
        assertEquals(0, foundSearch!!.index)

        // Security policy blocks dangerous targets, password fields, and sensitive system packages
        assertTrue(AppSecurityPolicy.isDangerousActionTarget(deleteBtn))
        assertNull(UiTreeNavigator.findActionButton(tree, "delete all notes"))
        assertTrue(AppSecurityPolicy.isSensitivePasswordField(passwordField))
        assertTrue(AppSecurityPolicy.isBlockedSensitivePackage("com.google.android.packageinstaller"))
        assertTrue(AppSecurityPolicy.isBlockedSensitivePackage("com.example.mybank.app"))
        assertFalse(AppSecurityPolicy.isBlockedSensitivePackage("com.example.notes"))

        // Self-learning AppUiMemoryStore remembers structural IDs without storing private/password fields
        val memFile = File(System.getProperty("java.io.tmpdir"), "turnedoff_uimem_${System.nanoTime()}.json")
        try {
            val store = AppUiMemoryStore(memFile)
            store.learnFromUiTree("com.example.notes", "Notes", tree, nowMillis = 12345L)
            val reloaded = AppUiMemoryStore(memFile)
            val profile = reloaded.getProfile("com.example.notes")
            assertNotNull(profile)
            assertTrue(profile!!.searchInputIds.contains("search_query_input"))
            assertFalse(profile.knownControls.values.contains("btn_delete_all"))
            assertFalse(profile.knownControls.values.contains("password_input"))
        } finally {
            memFile.delete()
        }
    }
}
