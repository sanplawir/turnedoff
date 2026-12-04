package com.turnedoff.app.ai

import com.turnedoff.app.data.Article
import com.turnedoff.app.data.Citation
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SynthesisResponse(
    val answer: String,
    val citations: List<Citation>,
    val engineUsed: String,
    val canQueue: Boolean
)

object OfflineSynthesizer {

    private val sentenceSplitRegex = Regex("(?<=[.!?])\\s+")

    fun synthesize(
        userQuery: String,
        retrieval: RagRetrievalResult,
        totalCachedArticles: Int,
        lastSyncTimestamp: Long
    ): SynthesisResponse {
        if (totalCachedArticles == 0) {
            return SynthesisResponse(
                answer = "Your offline knowledge base is empty right now. Connect to Wi-Fi or mobile data and tap Sync Now in the Feeds tab—or queue this question below so turnedoff fetches the answer automatically when you reconnect.",
                citations = emptyList(),
                engineUsed = "Offline RAG Engine",
                canQueue = true
            )
        }

        if (!retrieval.hasStrongMatch || retrieval.scoredArticles.isEmpty()) {
            val syncLabel = formatRelativeFreshness(lastSyncTimestamp)
            return SynthesisResponse(
                answer = "I searched $totalCachedArticles locally cached articles ($syncLabel), and none directly cover \"$userQuery\".\n\nTo avoid guessing or making facts up, I won't invent an answer. Tap Queue for Next Sync below and I'll automatically gather fresh coverage the moment you go back online.",
                citations = emptyList(),
                engineUsed = "Offline RAG Engine",
                canQueue = true
            )
        }

        val topArticles = retrieval.scoredArticles.map { it.article }.take(5)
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

        val sb = StringBuilder()
        val header = when {
            retrieval.isBroadDigest && retrieval.detectedCategory != null ->
                "Here is your offline ${retrieval.detectedCategory.displayName} briefing from synced articles:"
            retrieval.isBroadDigest ->
                "Here is your latest offline news digest from synced articles:"
            else ->
                "Based on ${topArticles.size} locally synced ${if (topArticles.size == 1) "article" else "articles"} matching your question:"
        }
        sb.appendLine(header)
        sb.appendLine()

        val seenFingerprints = mutableListOf<Set<String>>()
        topArticles.forEachIndexed { idx, article ->
            val citationNum = idx + 1
            val bestSnippet = extractBestSnippet(article, retrieval.queryTerms, seenFingerprints)
            val dateTag = formatShortDate(article.publishedAt)
            sb.appendLine("• ${article.title} [$citationNum]")
            if (bestSnippet.isNotBlank() && !bestSnippet.equals(article.title, ignoreCase = true)) {
                sb.appendLine("  $bestSnippet")
            }
            sb.appendLine("  (${article.sourceName} · $dateTag)")
            if (idx < topArticles.lastIndex) sb.appendLine()
        }

        if (lastSyncTimestamp > 0L) {
            sb.appendLine()
            sb.append("Knowledge snapshot: ${formatRelativeFreshness(lastSyncTimestamp)}. Tap any citation below to read the full article offline.")
        }

        return SynthesisResponse(
            answer = sb.toString().trim(),
            citations = citations,
            engineUsed = "Offline RAG Engine",
            canQueue = false
        )
    }

    internal fun extractBestSnippet(
        article: Article,
        queryTerms: List<String>,
        seenFingerprints: MutableList<Set<String>>
    ): String {
        val rawText = article.content.ifBlank { article.summary }
        val sentences = rawText
            .replace("\n", " ")
            .split(sentenceSplitRegex)
            .map { it.trim() }
            .filter { it.length in 35..340 }
            .take(12)

        if (sentences.isEmpty()) {
            return article.summary.take(240)
        }

        val scored = sentences.mapIndexed { idx, sentence ->
            val lower = sentence.lowercase(Locale.US)
            val termHits = queryTerms.count { lower.contains(it) }
            val leadBonus = if (idx == 0) 1.5 else if (idx == 1) 0.75 else 0.0
            sentence to (termHits * 3.0 + leadBonus)
        }.sortedByDescending { it.second }

        for ((candidate, _) in scored) {
            val tokens = tokenize(candidate)
            val isDuplicate = seenFingerprints.any { prev -> jaccard(prev, tokens) > 0.65 }
            if (!isDuplicate) {
                seenFingerprints.add(tokens)
                return candidate
            }
        }
        return scored.first().first
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 }
            .toSet()

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.intersect(b).size.toDouble()
        val union = a.union(b).size.toDouble()
        return if (union == 0.0) 0.0 else inter / union
    }

    fun formatShortDate(millis: Long): String {
        if (millis <= 0L) return "Recent"
        val sdf = SimpleDateFormat("MMM d, HH:mm", Locale.US)
        return sdf.format(Date(millis))
    }

    fun formatRelativeFreshness(timestamp: Long, now: Long = System.currentTimeMillis()): String {
        if (timestamp <= 0L) return "Not synced yet"
        val diffMin = ((now - timestamp).coerceAtLeast(0L)) / 60_000L
        return when {
            diffMin < 1 -> "Synced just now"
            diffMin < 60 -> "Synced ${diffMin}m ago"
            diffMin < 1440 -> "Synced ${diffMin / 60}h ago"
            else -> "Synced ${diffMin / 1440}d ago"
        }
    }
}
