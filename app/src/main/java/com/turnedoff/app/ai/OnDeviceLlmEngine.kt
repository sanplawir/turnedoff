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

/**
 * Wraps Google MediaPipe Tasks GenAI LlmInference for true on-device generative RAG.
 * Falls back cleanly to OfflineSynthesizer if no local .task/.bin model is active or on error.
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
        maxTokens: Int = 512
    ): SynthesisResponse {
        // Always enforce anti-hallucination gate before invoking the generative LLM
        if (totalCachedArticles == 0 || !retrieval.hasStrongMatch || retrieval.scoredArticles.isEmpty()) {
            return OfflineSynthesizer.synthesize(
                userQuery = userQuery,
                retrieval = retrieval,
                totalCachedArticles = totalCachedArticles,
                lastSyncTimestamp = lastSyncTimestamp
            )
        }

        val modelFile = activeModelPath?.let { File(it) }
        if (modelFile == null || !modelFile.exists() || !modelFile.canRead()) {
            return OfflineSynthesizer.synthesize(
                userQuery = userQuery,
                retrieval = retrieval,
                totalCachedArticles = totalCachedArticles,
                lastSyncTimestamp = lastSyncTimestamp
            )
        }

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

        val prompt = buildGroundedPrompt(userQuery, topArticles)

        return withContext(Dispatchers.Default) {
            try {
                val generated = mutex.withLock {
                    val llm = getOrCreateInference(modelFile.absolutePath, maxTokens)
                    llm.generateResponse(prompt)?.trim().orEmpty()
                }
                if (generated.isNotBlank()) {
                    SynthesisResponse(
                        answer = generated,
                        citations = citations,
                        engineUsed = activeModelName?.ifBlank { "Local LLM" } ?: "Local LLM",
                        canQueue = false
                    )
                } else {
                    OfflineSynthesizer.synthesize(userQuery, retrieval, totalCachedArticles, lastSyncTimestamp)
                }
            } catch (_: Throwable) {
                // Gracefully release native memory and fall back so the user always gets an offline answer
                release()
                OfflineSynthesizer.synthesize(userQuery, retrieval, totalCachedArticles, lastSyncTimestamp)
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

    internal fun buildGroundedPrompt(userQuery: String, articles: List<com.turnedoff.app.data.Article>): String {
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
            You are turnedoff, an offline-first news assistant running locally on Android.
            Answer the user's question concisely using ONLY the synced articles below.
            Cite facts inline with [1], [2], etc. Never invent facts not present in the articles.

            Synced Articles:
            $contextBlock
            User Question: $userQuery

            Answer:
        """.trimIndent()
    }
}
