@file:Suppress("DEPRECATION")

package com.turnedoff.app.ai

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.turnedoff.app.data.Citation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * JARVIS unified AI engine inside turnedoff:
 * 1. Deterministic exact solver (math, percentages, sqrt, clock/date, greetings).
 * 2. Grounded vault RAG (synced RSS news + auto-learned Wikipedia/DuckDuckGo entries)
 *    synthesized by the local MediaPipe LLM (when installed) or OfflineSynthesizer.
 * 3. Unrestricted JARVIS offline reasoning when a local LLM is installed (never refuses
 *    general questions), while transparently disclosing offline status & offering Queue
 *    for Next Sync on live/realtime questions to prevent fabricating breaking facts.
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
        maxTokens: Int = 512,
        isOnline: Boolean = false,
        justLearnedOnline: Boolean = false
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

        // Tier 2: Grounded local vault matches (RSS news + auto-learned Wikipedia/DuckDuckGo knowledge)
        if (totalCachedArticles > 0 && retrieval.hasStrongMatch && retrieval.scoredArticles.isNotEmpty()) {
            val topArticles = retrieval.scoredArticles.map { it.article }.take(4)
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

            if (hasUsableModel) {
                val prompt = buildGroundedKnowledgePrompt(userQuery, topArticles)
                val generated = runInferenceSafe(modelFile!!.absolutePath, prompt, maxTokens)
                if (!generated.isNullOrBlank()) {
                    val tag = if (justLearnedOnline) {
                        "JARVIS · ${activeModelName ?: "Local LLM"} · Learned & Saved Offline"
                    } else {
                        "JARVIS · ${activeModelName ?: "Local LLM"} · Grounded"
                    }
                    return SynthesisResponse(
                        answer = generated,
                        citations = citations,
                        engineUsed = tag,
                        canQueue = false,
                        spokenSummary = cleanForSpeech(generated)
                    )
                }
            }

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

        // Tier 3: Unrestricted JARVIS reasoning whenever a local LLM is installed!
        // Never refuses questions; for realtime/live queries while offline, clearly notes offline state + offers Queue.
        if (hasUsableModel) {
            val prompt = buildUnrestrictedJarvisPrompt(userQuery, isOfflineRealtime = !isOnline && looksLikeRealtime)
            val generated = runInferenceSafe(modelFile!!.absolutePath, prompt, maxTokens)
            if (!generated.isNullOrBlank()) {
                val finalAnswer = if (!isOnline && looksLikeRealtime) {
                    "$generated\n\nNote: You are currently offline, so I cannot verify live updates right now. Tap Queue for Next Sync below if you want me to fetch fresh online data automatically when reconnected."
                } else {
                    generated
                }
                return SynthesisResponse(
                    answer = finalAnswer,
                    citations = emptyList(),
                    engineUsed = "JARVIS · ${activeModelName ?: "Local LLM"} (Offline Thinking)",
                    canQueue = !isOnline && looksLikeRealtime,
                    spokenSummary = cleanForSpeech(generated)
                )
            }
        }

        // Tier 4: No downloaded LLM yet and no vault match
        if (looksLikeRealtime) {
            return OfflineSynthesizer.synthesize(
                userQuery = userQuery,
                retrieval = retrieval,
                totalCachedArticles = totalCachedArticles,
                lastSyncTimestamp = lastSyncTimestamp
            )
        }

        val guide = if (isOnline) {
            "I couldn't find an instant encyclopedia article for \"$userQuery\" right now. Download a local model (Qwen 2.5 0.5B or 1.5B) in the Models tab so JARVIS can reason independently about any topic offline—or tap Queue for Next Sync to retry."
        } else {
            "You're offline and no local LLM is installed yet. I can already solve math (like 1 + 1), tell time, and recall anything you previously searched or synced—and if you download Qwen 2.5 in the Models tab, I can think through and answer any general question completely offline!\n\nYou can also tap Queue for Next Sync below and I'll look up \"$userQuery\" automatically when you reconnect."
        }
        return SynthesisResponse(
            answer = guide,
            citations = emptyList(),
            engineUsed = "JARVIS Lite · Offline",
            canQueue = true,
            spokenSummary = "To let me answer any open-ended question offline, download Qwen 2.5 in the Models tab, or tap Queue for Next Sync."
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
            .setMaxTokens(maxTokens.coerceIn(256, 1024))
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

    internal fun buildGroundedKnowledgePrompt(userQuery: String, articles: List<com.turnedoff.app.data.Article>): String {
        val contextBlock = buildString {
            articles.forEachIndexed { idx, article ->
                val date = OfflineSynthesizer.formatShortDate(article.publishedAt)
                val body = article.content.ifBlank { article.summary }.take(650)
                appendLine("[${idx + 1}] ${article.title} (${article.sourceName}, $date)")
                appendLine(body)
                appendLine()
            }
        }
        return """
            You are JARVIS, a smart, friendly, concise offline-first AI companion inside turnedoff.
            Use the verified local knowledge entries below together with clear reasoning to answer the user's question accurately.
            Cite retrieved facts inline as [1], [2], etc. Never fabricate facts that contradict or aren't supported by the sources for recent events.

            Verified Local Knowledge:
            $contextBlock
            User Question: $userQuery

            JARVIS:
        """.trimIndent()
    }

    internal fun buildUnrestrictedJarvisPrompt(userQuery: String, isOfflineRealtime: Boolean): String {
        val realtimeRule = if (isOfflineRealtime) {
            "The user is currently OFFLINE and this question may depend on live or breaking information. Give helpful background reasoning without inventing live numbers, scores, weather, or breaking events."
        } else {
            "Answer thoughtfully, clearly, and concisely using your reasoning and general knowledge. Never invent fake citations or pretend to know live breaking data."
        }
        return """
            You are JARVIS, a smart, helpful, warm AI friend running 100% locally on the user's Android phone.
            $realtimeRule

            User: $userQuery

            JARVIS:
        """.trimIndent()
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
