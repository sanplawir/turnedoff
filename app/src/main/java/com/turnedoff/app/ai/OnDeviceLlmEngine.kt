@file:Suppress("DEPRECATION")

package com.turnedoff.app.ai

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.turnedoff.app.data.Article
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.Citation
import com.turnedoff.app.data.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * JARVIS unified AI engine inside turnedoff:
 * 1. Deterministic exact solver (math, percentages, sqrt, clock/date, greetings).
 * 2. Deep Multi-Turn Local LLM Reasoning (MediaPipe GenAI) with full conversation memory
 *    and strict anti-disguise grounding — only injects high-precision vault references
 *    and instructs JARVIS to ignore tangential notes and answer the true depth & scope.
 * 3. Honest OfflineSynthesizer fallback when no local LLM is installed yet.
 */
class OnDeviceLlmEngine(private val context: Context) {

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
        recentHistory: List<ChatMessage> = emptyList()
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

        // Tier 2: When a local LLM is active, ALWAYS let JARVIS reason deeply with conversation context!
        if (hasUsableModel) {
            val topArticles = if (hasHighPrecisionVaultHits) {
                retrieval.scoredArticles.map { it.article }.take(3)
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

            val generated = runInferenceSafe(modelFile!!.absolutePath, prompt, maxTokens)
            if (!generated.isNullOrBlank()) {
                val showOfflineNote = !isOnline && looksLikeRealtime && topArticles.isEmpty()
                val finalAnswer = if (showOfflineNote) {
                    "$generated\n\nNote: You are currently offline, so I cannot verify live updates right now. Tap Queue for Next Sync below if you want me to fetch verified live coverage automatically when reconnected."
                } else {
                    generated
                }

                // Only attach Citation Cards if sources genuinely matched AND weren't ignored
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
                    else -> "JARVIS · ${activeModelName ?: "Local LLM"} · Deep Reasoning"
                }

                return SynthesisResponse(
                    answer = finalAnswer,
                    citations = finalCitations,
                    engineUsed = label,
                    canQueue = showOfflineNote,
                    spokenSummary = cleanForSpeech(generated)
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

    private suspend fun runInferenceSafe(modelPath: String, prompt: String, maxTokens: Int): String? {
        return withContext(Dispatchers.Default) {
            try {
                mutex.withLock {
                    val llm = getOrCreateInference(modelPath, maxTokens)
                    llm.generateResponse(prompt)?.trim()
                }
            } catch (_: Throwable) {
                release()
                null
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

        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelPath)
            .setMaxTokens(maxTokens.coerceIn(512, 1536))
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
        recentHistory: List<ChatMessage>
    ): String {
        val historyBlock = formatHistoryBlock(recentHistory)
        val contextBlock = buildString {
            articles.forEachIndexed { idx, article ->
                val date = OfflineSynthesizer.formatShortDate(article.publishedAt)
                val body = article.content.ifBlank { article.summary }.take(600)
                appendLine("[${idx + 1}] ${article.title} (${article.sourceName}, $date)")
                appendLine(body)
                appendLine()
            }
        }

        val groundingGuidance = if (intent == QueryIntent.NEWS_BRIEFING) {
            "Synthesize a clear, direct briefing from the relevant notes below and cite inline as [1], [2]. Do not invent facts outside the sources."
        } else {
            "First understand the true depth, nuance, and full scope of the user's question. Use a reference note below ONLY if it directly and accurately answers the question (citing [1], [2]); if any note is tangential or irrelevant, completely ignore it and answer thoroughly using your own reasoning."
        }

        return buildString {
            appendLine("You are JARVIS, a deeply insightful, warm, accurate AI companion running locally on the user's Android phone.")
            appendLine(groundingGuidance)
            appendLine("Never disguise loosely related keyword matches as an answer.")
            if (historyBlock.isNotBlank()) {
                appendLine()
                appendLine("Recent Conversation:")
                appendLine(historyBlock)
            }
            appendLine()
            appendLine("Optional Verified Reference Notes:")
            appendLine(contextBlock)
            appendLine("User: $userQuery")
            appendLine()
            append("JARVIS:")
        }
    }

    internal fun buildUnrestrictedDeepPrompt(
        userQuery: String,
        isOfflineRealtime: Boolean,
        recentHistory: List<ChatMessage>
    ): String {
        val historyBlock = formatHistoryBlock(recentHistory)
        val realtimeRule = if (isOfflineRealtime) {
            "The user is currently OFFLINE and this question may involve live or breaking information. Share thoughtful context and reasoning without fabricating live scores, weather, prices, or current events."
        } else {
            "Understand the full depth, context, and intent behind the user's question. Provide a thoughtful, well-structured, direct answer that explains the 'why' and 'how' clearly—not a shallow keyword response."
        }
        return buildString {
            appendLine("You are JARVIS, a smart, empathetic, accurate AI friend running 100% locally on the user's Android phone.")
            appendLine(realtimeRule)
            appendLine("Never fabricate citations or pretend to know facts you are unsure about.")
            if (historyBlock.isNotBlank()) {
                appendLine()
                appendLine("Recent Conversation:")
                appendLine(historyBlock)
            }
            appendLine()
            appendLine("User: $userQuery")
            appendLine()
            append("JARVIS:")
        }
    }

    internal fun formatHistoryBlock(recentHistory: List<ChatMessage>): String {
        if (recentHistory.isEmpty()) return ""
        return recentHistory
            .takeLast(6)
            .joinToString("\n") { msg ->
                val speaker = if (msg.role == MessageRole.USER) "User" else "JARVIS"
                "$speaker: ${msg.content.replace("\n", " ").take(260)}"
            }
    }

    companion object {
        private val realtimeRegex = Regex(
            "\\b(today|today's|yesterday|tonight|right now|currently|breaking|latest|recent news|headlines|weather|forecast|stock price|bitcoin price|score|who won|election results|happening now)\\b",
            RegexOption.IGNORE_CASE
        )

        fun isRealtimeOrBreakingQuery(query: String): Boolean {
            return realtimeRegex.containsMatchIn(query.lowercase(Locale.US))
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
