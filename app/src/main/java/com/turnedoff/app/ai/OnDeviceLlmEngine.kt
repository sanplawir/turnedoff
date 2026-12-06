@file:Suppress("DEPRECATION")

package com.turnedoff.app.ai

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.turnedoff.app.data.Article
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.Citation
import com.turnedoff.app.data.MessageRole
import com.turnedoff.app.voice.JarvisLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

/**
 * JARVIS unified AI engine inside turnedoff:
 * 1. Deterministic exact solver (math, percentages, sqrt, clock/date, greetings).
 * 2. Anti-Hallucination Local LLM Engine (MediaPipe GenAI):
 *    - Fresh LlmInferenceSession per query (100% clean KV cache every turn) with low temperature (0.22f) & tight topK (24).
 *    - Strict Topic Isolation: injects ZERO prior chat history when the user changes topics (eliminating circling back).
 *      Only attaches a compact 1-turn context note when the query is a verified follow-up.
 *    - Strict ekv1280 prompt budget (<= 1,550 chars) and output sanitizer to prevent token overflow & role leakage.
 * 3. Honest OfflineSynthesizer fallback when no local LLM is installed yet.
 */
class OnDeviceLlmEngine(
    private val context: Context,
    private val inferenceTimeoutMs: Long = LLM_INFERENCE_TIMEOUT_MS,
    internal var customInferenceRunner: (suspend (modelPath: String, prompt: String, maxTokens: Int) -> String?)? = null
) {

    private data class InferenceAttempt(
        val text: String?,
        val errorReason: String? = null
    )

    private val mutex = Mutex()
    private var inference: LlmInference? = null
    private var loadedModelPath: String? = null

    suspend fun answerWithRag(
        userQuery: String,
        retrieval: RagRetrievalResult,
        totalCachedArticles: Int,
        lastSyncTimestamp: Long,
        activeModelPath: String?,
        activeModelName: String?,
        maxTokens: Int = 1024,
        isOnline: Boolean = false,
        justLearnedOnline: Boolean = false,
        recentHistory: List<ChatMessage> = emptyList(),
        allowDeviceActionTags: Boolean = false
    ): SynthesisResponse {
        // Tier 1: Exact local deterministic solver (math, time/date, greetings) — 0 hallucination
        LocalDeterministicSolver.trySolve(userQuery)?.let { quick ->
            return SynthesisResponse(
                answer = quick.answer,
                citations = emptyList(),
                engineUsed = quick.engineLabel,
                canQueue = false,
                spokenSummary = quick.spokenText
            )
        }

        val modelFile = activeModelPath?.let { File(it) }
        val hasUsableModel = modelFile != null && modelFile.exists() && modelFile.canRead()
        val looksLikeRealtime = isRealtimeOrBreakingQuery(userQuery)
        val hasHighPrecisionVaultHits = totalCachedArticles > 0 &&
            retrieval.hasStrongMatch &&
            retrieval.scoredArticles.isNotEmpty()

        // Tier 2: Local LLM via clean per-turn LlmInferenceSession with strict topic isolation
        if (hasUsableModel) {
            val topArticles = if (hasHighPrecisionVaultHits) {
                retrieval.scoredArticles.map { it.article }.take(MAX_GROUNDED_ARTICLES)
            } else {
                emptyList()
            }

            val citations = topArticles.mapIndexed { idx, article ->
                Citation(
                    index = idx + 1,
                    articleId = article.id,
                    title = article.title,
                    sourceName = article.sourceName,
                    publishedAt = article.publishedAt,
                    category = article.category.displayName
                )
            }

            // Pure Q&A mode: NEVER inject device-action tags into Q&A/conversation prompts!
            // Device commands are routed separately before/outside Q&A so small models never leak ACTION: tags.
            val prompt = if (topArticles.isNotEmpty()) {
                buildGroundedDeepPrompt(
                    userQuery = userQuery,
                    articles = topArticles,
                    intent = retrieval.intent,
                    recentHistory = recentHistory
                )
            } else {
                buildUnrestrictedDeepPrompt(
                    userQuery = userQuery,
                    isOfflineRealtime = !isOnline && looksLikeRealtime,
                    recentHistory = recentHistory
                )
            }

            val attempt = runInferenceSafe(modelFile!!.absolutePath, prompt, maxTokens)
            val generated = attempt.text?.let { sanitizeGeneratedAnswer(it) }
                ?.takeIf { !com.turnedoff.app.voice.JarvisDeviceCommandExecutor.containsOnlyActionGarbage(it) }

            if (!generated.isNullOrBlank()) {
                val showOfflineNote = !isOnline && looksLikeRealtime && topArticles.isEmpty()
                val finalAnswer = if (showOfflineNote) {
                    "$generated\n\nNote: You are currently offline, so I cannot verify live updates right now. Tap Queue for Next Sync below if you want me to fetch verified live coverage automatically when reconnected."
                } else {
                    generated
                }

                val finalCitations = if (topArticles.isNotEmpty() &&
                    (retrieval.intent == QueryIntent.NEWS_BRIEFING || generated.contains("[1]") || topArticles.any { LocalRagSearchEngine.isEncyclopediaSource(it.sourceName) })
                ) {
                    citations
                } else {
                    emptyList()
                }

                val label = when {
                    justLearnedOnline && finalCitations.isNotEmpty() -> "JARVIS · ${activeModelName ?: "Local LLM"} · Learned & Grounded"
                    finalCitations.isNotEmpty() -> "JARVIS · ${activeModelName ?: "Local LLM"} · Grounded"
                    else -> "JARVIS · ${activeModelName ?: "Local LLM"} · Local Reasoning"
                }

                return SynthesisResponse(
                    answer = finalAnswer,
                    citations = finalCitations,
                    engineUsed = label,
                    canQueue = showOfflineNote,
                    spokenSummary = cleanForSpeech(generated)
                )
            }

            // Local LLM was configured & readable, but timed out, threw an error, or returned empty output.
            val reason = attempt.errorReason ?: "the local model returned an empty response"
            JarvisLog.e("ACTION_RESULT", "Local LLM failed to answer query=\"$userQuery\": $reason")
            if (!hasHighPrecisionVaultHits) {
                val errMsg = "I couldn't generate an answer ($reason)."
                return SynthesisResponse(
                    answer = errMsg,
                    citations = emptyList(),
                    engineUsed = "JARVIS · LLM Error",
                    canQueue = !isOnline && looksLikeRealtime,
                    spokenSummary = errMsg
                )
            }
        }

        // Tier 3: No local LLM downloaded yet -> ONLY return vault synthesis if strictly relevant!
        if (hasHighPrecisionVaultHits) {
            val synthesized = OfflineSynthesizer.synthesize(
                userQuery = userQuery,
                retrieval = retrieval,
                totalCachedArticles = totalCachedArticles,
                lastSyncTimestamp = lastSyncTimestamp
            )
            return if (justLearnedOnline) {
                synthesized.copy(engineUsed = "JARVIS · Learned Online & Saved Offline")
            } else {
                synthesized
            }
        }

        // Tier 4: Honest, non-disguised fallback when no local LLM is installed & no strong match exists
        return OfflineSynthesizer.synthesize(
            userQuery = userQuery,
            retrieval = retrieval,
            totalCachedArticles = totalCachedArticles,
            lastSyncTimestamp = lastSyncTimestamp
        )
    }

    /**
     * Isolated single-purpose intent classifier for indirect device instructions (e.g. "I need to wake up at 6:30").
     * Runs completely separate from Q&A chat and NEVER returns raw tag text to the user.
     */
    suspend fun classifyDeviceCommand(
        userQuery: String,
        activeModelPath: String?
    ): com.turnedoff.app.voice.DeviceCommand? {
        if (!shouldOfferDeviceActionClassifier(userQuery)) return null
        val modelFile = activeModelPath?.let { File(it) } ?: return null
        if (!modelFile.exists() || !modelFile.canRead()) return null

        val prompt = buildString {
            appendLine("Classify whether this user request is a device command or NONE.")
            appendLine("Valid outputs (one line only):")
            appendLine("OPEN_APP|<app>")
            appendLine("YOUTUBE_SEARCH|<query>")
            appendLine("GOOGLE_SEARCH|<query>")
            appendLine("SPOTIFY_SEARCH|<query>")
            appendLine("MAPS_SEARCH|<query>")
            appendLine("SET_ALARM|<HH:MM>")
            appendLine("SET_TIMER|<seconds>")
            appendLine("FLASHLIGHT|<ON or OFF>")
            appendLine("MEDIA|<PLAY, PAUSE, NEXT, or PREVIOUS>")
            appendLine("SETTINGS|<WIFI, BLUETOOTH, or SETTINGS>")
            appendLine("CAMERA")
            appendLine("APP_FIND_OPEN|<app>|<item>")
            appendLine("NONE")
            appendLine()
            append("User request: ${userQuery.trim()}")
        }
        val attempt = runInferenceSafe(modelFile.absolutePath, prompt, 96, timeoutMs = 10_000L)
        val raw = attempt.text ?: return null
        return com.turnedoff.app.voice.JarvisDeviceCommandExecutor.parseStructuredClassifierLine(raw)
    }

    /**
     * Isolated UI element picker for unfamiliar apps when deterministic text matching isn't confident.
     * Returns a valid index from [validIndices] or null.
     */
    suspend fun pickUiElementIndex(
        goal: String,
        numberedScreenMenu: String,
        validIndices: Set<Int>,
        activeModelPath: String?
    ): Int? {
        if (validIndices.isEmpty() || numberedScreenMenu.isBlank()) return null
        val modelFile = activeModelPath?.let { File(it) } ?: return null
        if (!modelFile.exists() || !modelFile.canRead()) return null

        val prompt = buildString {
            appendLine("You are selecting one Android UI control to tap for the user's goal.")
            appendLine("Reply with ONLY the integer index number (e.g. 2) or NONE. Do not explain.")
            appendLine()
            appendLine("Goal: ${goal.trim()}")
            appendLine("Controls:")
            appendLine(numberedScreenMenu.take(900))
        }
        val raw = runInferenceSafe(modelFile.absolutePath, prompt, 24, timeoutMs = 8_000L).text?.trim() ?: return null
        if (raw.contains("NONE", ignoreCase = true)) return null
        val parsed = Regex("\\b(\\d{1,2})\\b").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return parsed?.takeIf { it in validIndices }
    }

    private suspend fun runInferenceSafe(
        modelPath: String,
        prompt: String,
        maxTokens: Int,
        timeoutMs: Long = inferenceTimeoutMs
    ): InferenceAttempt {
        return withContext(Dispatchers.Default) {
            val startMs = System.currentTimeMillis()
            JarvisLog.d("ACTION_CHOSEN", "Starting local LLM inference (maxTokens=$maxTokens, timeoutMs=$timeoutMs)")
            try {
                val result = withTimeoutOrNull(timeoutMs) {
                    val override = customInferenceRunner
                    if (override != null) {
                        override(modelPath, prompt, maxTokens)?.trim()
                    } else {
                        mutex.withLock {
                            val llm = getOrCreateInference(modelPath, maxTokens)
                            val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                                .setTemperature(LOW_HALLUCINATION_TEMPERATURE)
                                .setTopK(LOW_HALLUCINATION_TOP_K)
                                .setTopP(LOW_HALLUCINATION_TOP_P)
                                .setRandomSeed((System.nanoTime() and 0x7FFFFFFFL).toInt())
                                .build()

                            LlmInferenceSession.createFromOptions(llm, sessionOptions).use { session ->
                                session.addQueryChunk(prompt)
                                session.generateResponse()?.trim()
                            }
                        }
                    }
                }
                val elapsed = System.currentTimeMillis() - startMs
                when {
                    result == null -> {
                        val reason = "model timed out after ${timeoutMs / 1000}s or returned null"
                        JarvisLog.e("ACTION_RESULT", "Local LLM inference failed after ${elapsed}ms: $reason")
                        InferenceAttempt(text = null, errorReason = reason)
                    }
                    result.isBlank() -> {
                        val reason = "model returned an empty response"
                        JarvisLog.e("ACTION_RESULT", "Local LLM returned blank output after ${elapsed}ms")
                        InferenceAttempt(text = null, errorReason = reason)
                    }
                    else -> {
                        JarvisLog.d("ACTION_RESULT", "Local LLM generated ${result.length} chars in ${elapsed}ms")
                        InferenceAttempt(text = result, errorReason = null)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                JarvisLog.e("ACTION_RESULT", "Local LLM inference threw exception: $reason", t)
                release()
                InferenceAttempt(text = null, errorReason = reason)
            }
        }
    }

    private fun getOrCreateInference(modelPath: String, maxTokens: Int): LlmInference {
        val current = inference
        if (current != null && loadedModelPath == modelPath) {
            return current
        }
        runCatching { current?.close() }
        inference = null
        loadedModelPath = null

        // Keep maxTokens safely inside ekv1280 (1,280 total token KV cache) to prevent repetition & drift
        val safeMaxTokens = maxTokens.coerceIn(512, SAFE_KV_MAX_TOKENS)
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelPath)
            .setMaxTokens(safeMaxTokens)
            .setMaxTopK(40)
            .build()

        val created = LlmInference.createFromOptions(context.applicationContext, options)
        inference = created
        loadedModelPath = modelPath
        return created
    }

    suspend fun release() {
        mutex.withLock {
            runCatching { inference?.close() }
            inference = null
            loadedModelPath = null
        }
    }

    internal fun buildGroundedDeepPrompt(
        userQuery: String,
        articles: List<Article>,
        intent: QueryIntent,
        recentHistory: List<ChatMessage>,
        @Suppress("UNUSED_PARAMETER") allowDeviceActionTags: Boolean = false
    ): String {
        val followUpContext = buildSingleFollowUpContextIfRelevant(userQuery, recentHistory)
        val contextBlock = buildString {
            articles.take(MAX_GROUNDED_ARTICLES).forEachIndexed { idx, article ->
                val date = OfflineSynthesizer.formatShortDate(article.publishedAt)
                val body = article.content.ifBlank { article.summary }
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .take(MAX_ARTICLE_SNIPPET_CHARS)
                appendLine("[${idx + 1}] ${article.title.take(100)} (${article.sourceName}, $date): $body")
            }
        }.trim()

        val rule = if (intent == QueryIntent.NEWS_BRIEFING) {
            "Answer ONLY the current question completely using the verified notes below (cite [1], [2]). Do NOT invent facts outside the notes."
        } else {
            "Answer ONLY the current question directly, accurately, and completely. Use a reference note ONLY if it directly answers the current question (cite [1], [2]). Never repeat previous topics, never output ACTION: tags, and do NOT invent names, dates, or statistics—if unsure, say so honestly."
        }

        val raw = buildString {
            appendLine("You are JARVIS, an accurate, honest local AI assistant.")
            appendLine(rule)
            if (followUpContext.isNotBlank()) {
                appendLine()
                appendLine(followUpContext)
            }
            if (contextBlock.isNotBlank()) {
                appendLine()
                appendLine("Verified Reference Notes:")
                appendLine(contextBlock)
            }
            appendLine()
            append("Current question to answer now: ${userQuery.trim()}")
        }
        return clampPromptToSafeBudget(raw, userQuery)
    }

    internal fun buildUnrestrictedDeepPrompt(
        userQuery: String,
        isOfflineRealtime: Boolean,
        recentHistory: List<ChatMessage>,
        @Suppress("UNUSED_PARAMETER") allowDeviceActionTags: Boolean = false
    ): String {
        val followUpContext = buildSingleFollowUpContextIfRelevant(userQuery, recentHistory)
        val guidance = if (isOfflineRealtime) {
            "Answer ONLY the current question. The user is OFFLINE—do NOT invent live scores, weather, prices, or current events; explain honestly what cannot be verified offline."
        } else {
            "Answer ONLY the current question directly, accurately, and completely in natural language. Never output ACTION: tags or internal syntax. Never repeat previous topics. Do NOT invent names, dates, statistics, or facts—if you are not sure, state honestly that you are unsure."
        }

        val raw = buildString {
            appendLine("You are JARVIS, an accurate, honest local AI assistant.")
            appendLine(guidance)
            if (followUpContext.isNotBlank()) {
                appendLine()
                appendLine(followUpContext)
            }
            appendLine()
            append("Current question to answer now: ${userQuery.trim()}")
        }
        return clampPromptToSafeBudget(raw, userQuery)
    }

    companion object {
        const val SAFE_KV_MAX_TOKENS = 1024
        const val MAX_PROMPT_CHARS = 1550
        const val LLM_INFERENCE_TIMEOUT_MS = 25_000L
        private const val MAX_GROUNDED_ARTICLES = 2
        private const val MAX_ARTICLE_SNIPPET_CHARS = 340
        private const val LOW_HALLUCINATION_TEMPERATURE = 0.22f
        private const val LOW_HALLUCINATION_TOP_K = 24
        private const val LOW_HALLUCINATION_TOP_P = 0.85f

        private val realtimeRegex = Regex(
            "\\b(today|today's|yesterday|tonight|right now|currently|breaking|latest|recent news|headlines|weather|forecast|stock price|bitcoin price|score|who won|election results|happening now)\\b",
            RegexOption.IGNORE_CASE
        )

        private val explicitFollowUpPhraseRegex = Regex(
            "^(and\\b|but\\b|so\\b|why\\b|how so\\b|explain more|tell me more|more details|elaborate|continue|go on|keep going|give an example|give me an example|for example|simplify|can you simplify|can you explain (the |that |this |it )?.*(simply|more|again|point)|what about|how about|what does that mean|what does it mean|how does that work|how does it work|why does that|why is that|why is it|compare them|in simpler terms|shorter please|longer please)",
            RegexOption.IGNORE_CASE
        )

        private val unresolvedPronounRegex = Regex(
            "\\b(it|its|that|this|they|them|their|those|these|he|him|his|she|her|the previous|above|earlier)\\b",
            RegexOption.IGNORE_CASE
        )

        private val leakedEndTokensRegex = Regex(
            "<\\|im_end\\|>|<\\|im_start\\|>|<\\|endoftext\\|>|<end_of_turn>|<start_of_turn>|</s>",
            RegexOption.IGNORE_CASE
        )

        private val leakedRoleTurnRegex = Regex(
            "\\n\\s*(User|Human|Question|Assistant|JARVIS)\\s*:",
            RegexOption.IGNORE_CASE
        )

        private val informationalQuestionStartRegex = Regex(
            "^(who|what|when|where|why|which|whose|whom|how|explain|describe|define|tell\\s+me\\s+about|summarize|compare|is|are|was|were|did|do|does|can\\s+you\\s+explain|could\\s+you\\s+explain)\\b",
            RegexOption.IGNORE_CASE
        )

        private val imperativeDeviceCueRegex = Regex(
            "\\b(open|launch|start|search|play|watch|alarm|wake|timer|countdown|flashlight|torch|wifi|wi-fi|bluetooth|settings|camera|spotify|youtube|google|maps|music|song|track|brightness|volume|remind\\s+me\\s+in)\\b",
            RegexOption.IGNORE_CASE
        )

        /**
         * Returns true ONLY when a query looks like an imperative device command rather than
         * a casual or informational question, preventing Qwen from hallucinating [ACTION:...] tags on Q&A.
         */
        fun shouldOfferDeviceActionClassifier(userQuery: String): Boolean {
            val trimmed = userQuery.trim()
            if (trimmed.isEmpty()) return false
            if (informationalQuestionStartRegex.containsMatchIn(trimmed)) return false
            return imperativeDeviceCueRegex.containsMatchIn(trimmed)
        }

        fun isRealtimeOrBreakingQuery(query: String): Boolean {
            return realtimeRegex.containsMatchIn(query.lowercase(Locale.US))
        }

        /**
         * Strict Topic-Isolation Gate:
         * Returns true ONLY when [currentQuery] is genuinely a follow-up to [lastUserQuestion].
         * Changing topics returns false -> ZERO previous chat history is injected into the LLM prompt.
         */
        fun isFollowUpQuestion(currentQuery: String, lastUserQuestion: String?): Boolean {
            val q = currentQuery.trim()
            val prev = lastUserQuestion?.trim().orEmpty()
            if (q.isBlank() || prev.isBlank()) return false

            val words = q.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (explicitFollowUpPhraseRegex.containsMatchIn(q)) return true

            // Short question with an unresolved back-reference pronoun (e.g. "Why does it happen?")
            if (words.size <= 10 && unresolvedPronounRegex.containsMatchIn(q)) {
                val qTerms = LocalRagSearchEngine.extractSearchTerms(q).toSet()
                // If the question introduces 3+ brand-new content terms that don't overlap with prev, treat as new topic
                val prevTerms = LocalRagSearchEngine.extractSearchTerms(prev).toSet()
                val overlap = qTerms.intersect(prevTerms).size
                if (overlap > 0 || qTerms.size <= 2) {
                    return true
                }
            }

            // Substantial shared topic keywords (>= 2 meaningful non-stopword terms in common)
            val currentTerms = LocalRagSearchEngine.extractSearchTerms(q).toSet()
            val prevTerms = LocalRagSearchEngine.extractSearchTerms(prev).toSet()
            if (currentTerms.size >= 2 && currentTerms.intersect(prevTerms).size >= 2) {
                return true
            }

            return false
        }

        /**
         * Builds at most ONE compact previous topic context note (NEVER a raw User:/JARVIS: transcript),
         * and ONLY when [isFollowUpQuestion] confirms the user is continuing the previous topic.
         */
        fun buildSingleFollowUpContextIfRelevant(
            userQuery: String,
            recentHistory: List<ChatMessage>
        ): String {
            if (recentHistory.isEmpty()) return ""
            val lastUserIdx = recentHistory.indexOfLast { it.role == MessageRole.USER }
            if (lastUserIdx < 0) return ""
            val lastUser = recentHistory[lastUserIdx]
            if (!isFollowUpQuestion(userQuery, lastUser.content)) {
                return ""
            }
            val lastAssistant = recentHistory
                .drop(lastUserIdx + 1)
                .firstOrNull { it.role == MessageRole.ASSISTANT }

            val compactPrevQ = com.turnedoff.app.voice.JarvisDeviceCommandExecutor.stripActionTags(lastUser.content)
                .replace(Regex("\\s+"), " ").trim().take(120)
            val compactPrevA = lastAssistant?.content
                ?.let { com.turnedoff.app.voice.JarvisDeviceCommandExecutor.stripActionTags(it) }
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(180)
                .orEmpty()

            return if (compactPrevA.isNotBlank()) {
                "Previous topic context (use ONLY because this is a follow-up): Earlier question was \"$compactPrevQ\" and brief answer was \"$compactPrevA\"."
            } else {
                "Previous topic context (use ONLY because this is a follow-up): Earlier question was \"$compactPrevQ\"."
            }
        }

        fun clampPromptToSafeBudget(prompt: String, userQuery: String): String {
            if (prompt.length <= MAX_PROMPT_CHARS) return prompt
            val suffix = "\n\nCurrent question to answer now: ${userQuery.trim()}"
            val headBudget = (MAX_PROMPT_CHARS - suffix.length - 4).coerceAtLeast(120)
            return prompt.take(headBudget).trimEnd() + "..." + suffix
        }

        fun sanitizeGeneratedAnswer(raw: String): String {
            var cleaned = raw.replace(leakedEndTokensRegex, "")
            // Remove leading "JARVIS:" / "Assistant:" echo if present
            cleaned = cleaned.replace(Regex("^\\s*(JARVIS|Assistant)\\s*:\\s*", RegexOption.IGNORE_CASE), "")
            // Stop immediately if a small model starts hallucinating a fake subsequent turn
            val turnLeak = leakedRoleTurnRegex.find(cleaned)
            if (turnLeak != null) {
                cleaned = cleaned.substring(0, turnLeak.range.first)
            }
            // Scrub any leaked [[ACTION:...]], [ACTION:...], or bare ACTION:GOOGLE_SEARCH tokens
            cleaned = com.turnedoff.app.voice.JarvisDeviceCommandExecutor.stripActionTags(cleaned)
            return cleaned.trim()
        }

        fun cleanForSpeech(text: String): String {
            return text
                .replace(Regex("\\[\\d+]"), "")
                .replace(Regex("[•*#_`]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(420)
        }
    }
}
