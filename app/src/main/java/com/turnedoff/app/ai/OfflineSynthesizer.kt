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
    val canQueue: Boolean,
    val spokenSummary: String = ""
)

object OfflineSynthesizer {

    private val sentenceSplitRegex = Regex("(?<=[.!?])\\s+")

    fun synthesize(
        userQuery: String,
        retrieval: RagRetrievalResult,
        totalCachedArticles: Int,
        lastSyncTimestamp: Long
    ): SynthesisResponse {
        // Honest refusal to disguise keyword snippets as deep reasoning when no local LLM is installed
        if (retrieval.intent == QueryIntent.DEEP_REASONING && (!retrieval.hasStrongMatch || retrieval.scoredArticles.isEmpty())) {
            val text = "That's a deeper question that requires real reasoning rather than keyword search—and I won't disguise unrelated snippets as an answer.\n\nTo let JARVIS genuinely understand depth, nuance, and follow-up context offline, download Qwen 2.5 1.5B (Standard — Recommended) or Qwen 2.5 0.5B in the Models tab."
            return SynthesisResponse(
                answer = text,
                citations = emptyList(),
                engineUsed = "JARVIS Lite · Needs Local LLM",
                canQueue = true,
                spokenSummary = "That question needs deep reasoning. Download Qwen 2.5 in the Models tab so I can think through it offline, or queue it for next sync."
            )
        }

        if (totalCachedArticles == 0) {
            val text = "Your offline knowledge vault is empty right now. Connect to Wi-Fi or mobile data and tap Sync Now in the Feeds tab—or queue this question below so JARVIS fetches verified knowledge automatically when you reconnect."
            return SynthesisResponse(
                answer = text,
                citations = emptyList(),
                engineUsed = "JARVIS Offline RAG",
                canQueue = true,
                spokenSummary = "Your offline vault is empty. Tap Sync Now when online, or queue this question for next sync."
            )
        }

        if (!retrieval.hasStrongMatch || retrieval.scoredArticles.isEmpty()) {
            val syncLabel = formatRelativeFreshness(lastSyncTimestamp)
            return SynthesisResponse(
                answer = "I checked $totalCachedArticles locally cached entries ($syncLabel), and none directly answer \"$userQuery\".\n\nI won't disguise loosely related articles as an answer or invent facts. Tap Queue for Next Sync below and I'll gather verified coverage the moment you go back online—or download Qwen 2.5 in the Models tab for full offline reasoning.",
                citations = emptyList(),
                engineUsed = "JARVIS Offline RAG",
                canQueue = true,
                spokenSummary = "None of your synced entries directly answer that yet. I can queue it for your next sync so I don't guess."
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

        val isEncyclopediaHit = topArticles.firstOrNull()?.let { LocalRagSearchEngine.isEncyclopediaSource(it.sourceName) } == true
        val sb = StringBuilder()

        if (isEncyclopediaHit && !retrieval.isBroadDigest) {
            // Direct, clean encyclopedia explanation (no bullet-list news format!)
            val primary = topArticles.first()
            val explanation = extractFocusedParagraph(primary, retrieval.queryTerms)
            sb.appendLine("${primary.title} [1]")
            sb.appendLine()
            sb.appendLine(explanation)
            if (topArticles.size > 1) {
                val extra = topArticles[1]
                val extraSnippet = extractBestSnippet(extra, retrieval.queryTerms, mutableListOf())
                if (extraSnippet.isNotBlank()) {
                    sb.appendLine()
                    sb.appendLine("Related context (${extra.title} [2]): $extraSnippet")
                }
            }
            sb.appendLine()
            sb.append("Saved in your local vault for offline recall. For deeper follow-up reasoning, activate Qwen 2.5 in the Models tab.")

            return SynthesisResponse(
                answer = sb.toString().trim(),
                citations = citations,
                engineUsed = "JARVIS Knowledge Vault",
                canQueue = false,
                spokenSummary = explanation.take(360)
            )
        }

        val header = when {
            retrieval.isBroadDigest && retrieval.detectedCategory != null ->
                "Here is your offline ${retrieval.detectedCategory.displayName} briefing from synced articles:"
            retrieval.isBroadDigest ->
                "Here is your latest offline news digest from synced articles:"
            else ->
                "Based on ${topArticles.size} directly matching local ${if (topArticles.size == 1) "source" else "sources"}:"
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
            sb.append("Knowledge snapshot: ${formatRelativeFreshness(lastSyncTimestamp)}. Tap any citation below to read offline.")
        }

        val spoken = buildString {
            append(header)
            topArticles.take(2).forEach { art ->
                append(" ")
                append(art.title)
                append(".")
            }
        }.take(380)

        return SynthesisResponse(
            answer = sb.toString().trim(),
            citations = citations,
            engineUsed = "JARVIS Offline RAG",
            canQueue = false,
            spokenSummary = spoken
        )
    }

    private fun extractFocusedParagraph(article: Article, queryTerms: List<String>): String {
        val rawText = article.content.ifBlank { article.summary }
        val sentences = rawText
            .replace("\n", " ")
            .split(sentenceSplitRegex)
            .map { it.trim() }
            .filter { it.length >= 20 }
            .take(8)
        if (sentences.isEmpty()) return rawText.take(600)

        val lead = sentences.first()
        val bestRest = sentences.drop(1)
            .sortedByDescending { s ->
                val lower = s.lowercase(Locale.US)
                queryTerms.count { lower.contains(it) }
            }
            .take(3)
        return (listOf(lead) + bestRest).distinct().joinToString(" ").take(900)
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
            .filter { it.length in 30..360 }
            .take(12)

        if (sentences.isEmpty()) {
            return article.summary.take(260)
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
