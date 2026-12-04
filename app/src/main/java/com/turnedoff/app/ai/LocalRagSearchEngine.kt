package com.turnedoff.app.ai

import com.turnedoff.app.data.Article
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.data.TurnedOffDatabase
import java.util.Locale
import kotlin.math.exp

data class ScoredArticle(
    val article: Article,
    val score: Double,
    val matchedTerms: Set<String>
)

data class RagRetrievalResult(
    val scoredArticles: List<ScoredArticle>,
    val queryTerms: List<String>,
    val isBroadDigest: Boolean,
    val detectedCategory: FeedCategory?,
    val hasStrongMatch: Boolean
)

class LocalRagSearchEngine(private val db: TurnedOffDatabase) {

    fun retrieve(userQuery: String, limit: Int = 5): RagRetrievalResult {
        val cleaned = userQuery.trim()
        if (cleaned.isEmpty()) {
            return RagRetrievalResult(emptyList(), emptyList(), false, null, false)
        }

        val detectedCategory = detectCategory(cleaned)
        val broadDigest = isBroadSummaryIntent(cleaned)
        val queryTerms = extractSearchTerms(cleaned)

        if (broadDigest && queryTerms.isEmpty()) {
            val recent = db.getRecentArticles(limit = limit, category = detectedCategory)
                .ifEmpty { if (detectedCategory != null) db.getRecentArticles(limit = limit) else emptyList() }
            val scored = recent.mapIndexed { idx, article ->
                ScoredArticle(article, score = 10.0 - idx * 0.5, matchedTerms = emptySet())
            }
            return RagRetrievalResult(
                scoredArticles = scored,
                queryTerms = emptyList(),
                isBroadDigest = true,
                detectedCategory = detectedCategory,
                hasStrongMatch = scored.isNotEmpty()
            )
        }

        val ftsQuery = buildFtsQuery(queryTerms)
        val candidates = if (ftsQuery.isNotBlank()) {
            val primary = db.searchArticlesFts(ftsQuery, category = detectedCategory, limit = 24)
            if (primary.isNotEmpty() || detectedCategory == null) primary
            else db.searchArticlesFts(ftsQuery, category = null, limit = 24)
        } else {
            emptyList()
        }

        val now = System.currentTimeMillis()
        val ranked = candidates.map { (article, bm25Score) ->
            val titleLower = article.title.lowercase(Locale.US)
            val bodyLower = "${article.summary} ${article.content}".lowercase(Locale.US)
            val matched = queryTerms.filter { term ->
                titleLower.contains(term) || bodyLower.contains(term)
            }.toSet()
            val titleHits = queryTerms.count { titleLower.contains(it) }
            val coverage = if (queryTerms.isNotEmpty()) matched.size.toDouble() / queryTerms.size else 0.0
            val ageHours = ((now - article.publishedAt).coerceAtLeast(0L)) / (1000.0 * 3600.0)
            val recencyBoost = 1.0 + 0.45 * exp(-ageHours / 72.0)

            val composite = (bm25Score.coerceAtLeast(0.1) + titleHits * 2.5 + coverage * 4.0) * recencyBoost
            ScoredArticle(article, composite, matched)
        }.sortedByDescending { it.score }

        val topMatches = ranked.take(limit)
        val strongMatch = when {
            topMatches.isEmpty() -> false
            queryTerms.size == 1 -> topMatches.first().matchedTerms.isNotEmpty()
            else -> topMatches.first().matchedTerms.size >= 1 &&
                (topMatches.first().matchedTerms.size.toDouble() / queryTerms.size >= 0.4 || topMatches.first().score >= 4.0)
        }

        if (!strongMatch && broadDigest) {
            val recent = db.getRecentArticles(limit = limit, category = detectedCategory)
            val scored = recent.mapIndexed { idx, article ->
                ScoredArticle(article, score = 8.0 - idx * 0.4, matchedTerms = emptySet())
            }
            return RagRetrievalResult(
                scoredArticles = scored,
                queryTerms = queryTerms,
                isBroadDigest = true,
                detectedCategory = detectedCategory,
                hasStrongMatch = scored.isNotEmpty()
            )
        }

        return RagRetrievalResult(
            scoredArticles = if (strongMatch) topMatches else emptyList(),
            queryTerms = queryTerms,
            isBroadDigest = broadDigest,
            detectedCategory = detectedCategory,
            hasStrongMatch = strongMatch
        )
    }

    companion object {
        private val stopWords = setOf(
            "a", "an", "the", "is", "are", "was", "were", "be", "been", "being",
            "in", "on", "at", "to", "for", "of", "with", "by", "from", "about",
            "into", "through", "during", "before", "after", "above", "below",
            "and", "or", "but", "if", "then", "than", "so", "as", "that", "this",
            "these", "those", "it", "its", "what", "whats", "who", "whom", "whose",
            "which", "when", "where", "why", "how", "can", "could", "would", "should",
            "do", "does", "did", "have", "has", "had", "will", "just", "me", "my",
            "tell", "give", "show", "find", "search", "summarize", "summary", "brief",
            "latest", "recent", "news", "update", "updates", "headlines", "today",
            "todays", "yesterday", "week", "happened", "happening", "going", "any",
            "new", "please", "hey", "hi", "hello", "catch", "up"
        )

        private val broadKeywords = setOf(
            "summarize", "summary", "digest", "brief", "briefing", "headlines",
            "latest", "recent", "news", "updates", "happened", "happening",
            "today", "catch", "top", "overview"
        )

        fun extractSearchTerms(query: String): List<String> {
            val categoryWords = setOf("world", "tech", "technology", "science", "business", "finance", "sports", "sport")
            val tokens = query.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .split(Regex("\\s+"))
                .filter { it.length >= 2 && it !in stopWords }
                .distinct()

            val nonCategory = tokens.filter { it !in categoryWords }
            return (if (nonCategory.isNotEmpty()) nonCategory else tokens).take(8)
        }

        fun buildFtsQuery(terms: List<String>): String {
            if (terms.isEmpty()) return ""
            return terms.joinToString(" OR ") { term ->
                val safe = term.replace(Regex("[^a-z0-9]"), "")
                if (safe.length >= 4) "\"$safe\"*" else "\"$safe\""
            }
        }

        fun detectCategory(query: String): FeedCategory? {
            val lower = query.lowercase(Locale.US)
            return when {
                Regex("\\b(tech|technology|software|ai|apple|google|microsoft|cyber|startup|chip|gadgets?)\\b").containsMatchIn(lower) -> FeedCategory.TECH
                Regex("\\b(science|space|nasa|physics|biology|climate|astronomy|research|medicine)\\b").containsMatchIn(lower) -> FeedCategory.SCIENCE
                Regex("\\b(business|economy|market|markets|stocks?|finance|inflation|crypto|fed|trade)\\b").containsMatchIn(lower) -> FeedCategory.BUSINESS
                Regex("\\b(sports?|football|soccer|nba|nfl|tennis|f1|cricket|olympics|championship|match|league)\\b").containsMatchIn(lower) -> FeedCategory.SPORTS
                Regex("\\b(world|global|international|diplomacy|geopolitics|europe|asia|middle east|un)\\b").containsMatchIn(lower) -> FeedCategory.WORLD
                else -> null
            }
        }

        fun isBroadSummaryIntent(query: String): Boolean {
            val words = query.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
            return words.any { it in broadKeywords }
        }
    }
}
