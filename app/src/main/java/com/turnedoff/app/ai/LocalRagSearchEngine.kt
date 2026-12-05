package com.turnedoff.app.ai

import com.turnedoff.app.data.Article
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.data.TurnedOffDatabase
import java.util.Locale
import kotlin.math.exp

enum class QueryIntent {
    NEWS_BRIEFING,
    DEEP_REASONING,
    FACTUAL_TOPIC
}

data class ScoredArticle(
    val article: Article,
    val score: Double,
    val matchedTerms: Set<String>,
    val coverage: Double
)

data class RagRetrievalResult(
    val scoredArticles: List<ScoredArticle>,
    val queryTerms: List<String>,
    val intent: QueryIntent,
    val isBroadDigest: Boolean,
    val detectedCategory: FeedCategory?,
    val hasStrongMatch: Boolean
)

class LocalRagSearchEngine(private val db: TurnedOffDatabase) {

    fun retrieve(userQuery: String, limit: Int = 5): RagRetrievalResult {
        val cleaned = userQuery.trim()
        if (cleaned.isEmpty()) {
            return RagRetrievalResult(emptyList(), emptyList(), QueryIntent.FACTUAL_TOPIC, false, null, false)
        }

        val intent = classifyIntent(cleaned)
        val detectedCategory = detectCategory(cleaned)
        val broadDigest = intent == QueryIntent.NEWS_BRIEFING && isBroadSummaryIntent(cleaned)
        val queryTerms = extractSearchTerms(cleaned)

        // Broad news digest explicitly requested (e.g. "Summarize today's news", "Latest in Tech")
        if (broadDigest && queryTerms.isEmpty()) {
            val recent = db.getRecentArticles(limit = limit, category = detectedCategory)
                .ifEmpty { if (detectedCategory != null) db.getRecentArticles(limit = limit) else emptyList() }
            val scored = recent.mapIndexed { idx, article ->
                ScoredArticle(article, score = 10.0 - idx * 0.5, matchedTerms = emptySet(), coverage = 1.0)
            }
            return RagRetrievalResult(
                scoredArticles = scored,
                queryTerms = emptyList(),
                intent = intent,
                isBroadDigest = true,
                detectedCategory = detectedCategory,
                hasStrongMatch = scored.isNotEmpty()
            )
        }

        if (queryTerms.isEmpty()) {
            return RagRetrievalResult(emptyList(), emptyList(), intent, false, detectedCategory, false)
        }

        // For multi-term queries, try strict AND first so multi-word concepts match accurately before OR fallback
        val strictFts = buildStrictAndFtsQuery(queryTerms)
        val broadFts = buildOrFtsQuery(queryTerms)
        val rawCandidates = mutableListOf<Pair<Article, Double>>()

        if (strictFts.isNotBlank()) {
            rawCandidates.addAll(db.searchArticlesFts(strictFts, category = null, limit = 16))
        }
        if (rawCandidates.size < 8 && broadFts.isNotBlank()) {
            val existingIds = rawCandidates.map { it.first.id }.toSet()
            db.searchArticlesFts(broadFts, category = null, limit = 24)
                .filter { it.first.id !in existingIds }
                .forEach { rawCandidates.add(it) }
        }

        val now = System.currentTimeMillis()
        val exactPhrase = if (queryTerms.size >= 2) queryTerms.take(3).joinToString(" ") else null

        val evaluated = rawCandidates.mapNotNull { (article, bm25Score) ->
            // Never hijack conceptual/deep reasoning questions with random RSS news articles!
            if (intent == QueryIntent.DEEP_REASONING && !isEncyclopediaSource(article.sourceName)) {
                return@mapNotNull null
            }

            val scored = scoreArticleRelevance(
                article = article,
                queryTerms = queryTerms,
                exactPhrase = exactPhrase,
                bm25Score = bm25Score,
                nowMillis = now
            )
            if (isArticleStrictlyRelevant(scored, queryTerms, exactPhrase, article)) scored else null
        }.sortedByDescending { it.score }

        val topMatches = evaluated.take(limit)
        val strongMatch = topMatches.isNotEmpty()

        if (!strongMatch && broadDigest) {
            val recent = db.getRecentArticles(limit = limit, category = detectedCategory)
            val scored = recent.mapIndexed { idx, article ->
                ScoredArticle(article, score = 8.0 - idx * 0.4, matchedTerms = emptySet(), coverage = 1.0)
            }
            return RagRetrievalResult(
                scoredArticles = scored,
                queryTerms = queryTerms,
                intent = intent,
                isBroadDigest = true,
                detectedCategory = detectedCategory,
                hasStrongMatch = scored.isNotEmpty()
            )
        }

        return RagRetrievalResult(
            scoredArticles = topMatches,
            queryTerms = queryTerms,
            intent = intent,
            isBroadDigest = false,
            detectedCategory = detectedCategory,
            hasStrongMatch = strongMatch
        )
    }

    companion object {
        private val encyclopediaSources = setOf("wikipedia", "duckduckgo")

        private val stopWords = setOf(
            "a", "an", "the", "is", "are", "was", "were", "be", "been", "being",
            "in", "on", "at", "to", "for", "of", "with", "by", "from", "about",
            "into", "through", "during", "before", "after", "above", "below",
            "and", "or", "but", "if", "then", "than", "so", "as", "that", "this",
            "these", "those", "it", "its", "what", "whats", "who", "whom", "whose",
            "which", "when", "where", "why", "how", "can", "could", "would", "should",
            "do", "does", "did", "have", "has", "had", "will", "just", "me", "my", "you", "your",
            "tell", "give", "show", "find", "search", "summarize", "summary", "brief",
            "latest", "recent", "news", "update", "updates", "headlines", "today",
            "todays", "yesterday", "week", "happened", "happening", "going", "any",
            "new", "please", "hey", "hi", "hello", "catch", "up", "jarvis",
            // Generic conversational/conceptual filler words that cause false single-word RSS matches
            "explain", "meaning", "mean", "means", "difference", "between", "compare",
            "work", "works", "working", "make", "makes", "making", "good", "better", "best",
            "bad", "worse", "worst", "people", "person", "human", "humans", "thing", "things",
            "way", "ways", "help", "think", "thinking", "know", "knowing", "life", "time",
            "use", "uses", "using", "used", "get", "gets", "getting", "like", "really",
            "actually", "feel", "feeling", "understand", "understanding", "depth", "scope",
            "simply", "simple", "easy", "hard", "step", "steps", "guide", "tips", "advice",
            "write", "writing", "code", "create", "build", "start", "stop", "change",
            "more", "most", "very", "much", "many", "some", "every", "always", "never",
            "right", "left", "big", "small", "first", "last", "long", "short", "old", "young",
            "high", "low", "day", "days", "year", "years", "something", "anything", "everything",
            "nothing", "someone", "anyone", "everyone", "need", "want", "try", "trying",
            "become", "becoming", "happen", "happens", "cause", "causes", "reason", "reasons",
            "effect", "effects", "example", "examples", "detail", "details", "pros", "cons"
        )

        private val broadNewsKeywords = setOf(
            "summarize", "summary", "digest", "brief", "briefing", "headlines",
            "latest", "recent", "news", "updates", "happened", "happening",
            "today", "catch", "top", "overview", "breaking"
        )

        private val newsIntentRegex = Regex(
            "\\b(news|headlines?|breaking|latest|recent|today'?s?|yesterday|tonight|this week|current events|weather|forecast|stock price|market today|score|who won|election results|happening now|catch me up|briefing|digest)\\b",
            RegexOption.IGNORE_CASE
        )

        private val deepReasoningRegex = Regex(
            "^(why|how does|how do|how can|how to|how would|explain|compare|what is the difference|difference between|help me|write|draft|code|debug|give me advice|what should i|should i|pros and cons|meaning of|analyze|break down|teach me|can you explain|could you explain|tell me why|why do|why does|why is|why are)\\b|\\b(in depth|deeply|step by step|step-by-step|eli5|for beginners|philosophy|advice|strategy|brainstorm|poem|story|essay|email|script|function in|algorithm)\\b",
            RegexOption.IGNORE_CASE
        )

        fun isEncyclopediaSource(sourceName: String): Boolean =
            sourceName.lowercase(Locale.US) in encyclopediaSources

        fun classifyIntent(query: String): QueryIntent {
            val cleaned = query.trim().lowercase(Locale.US)
            if (newsIntentRegex.containsMatchIn(cleaned)) {
                return QueryIntent.NEWS_BRIEFING
            }
            if (deepReasoningRegex.containsMatchIn(cleaned)) {
                return QueryIntent.DEEP_REASONING
            }
            return QueryIntent.FACTUAL_TOPIC
        }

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

        fun buildFtsQuery(terms: List<String>): String = buildOrFtsQuery(terms)

        fun buildStrictAndFtsQuery(terms: List<String>): String {
            if (terms.size < 2) return buildOrFtsQuery(terms)
            return terms.take(4).joinToString(" AND ") { term ->
                val safe = term.replace(Regex("[^a-z0-9]"), "")
                if (safe.length >= 4) "\"$safe\"*" else "\"$safe\""
            }
        }

        fun buildOrFtsQuery(terms: List<String>): String {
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
            return words.any { it in broadNewsKeywords }
        }

        internal fun scoreArticleRelevance(
            article: Article,
            queryTerms: List<String>,
            exactPhrase: String?,
            bm25Score: Double,
            nowMillis: Long
        ): ScoredArticle {
            val titleLower = article.title.lowercase(Locale.US)
            val bodyLower = "${article.summary} ${article.content}".lowercase(Locale.US)
            val fullLower = "$titleLower $bodyLower"

            val matched = queryTerms.filter { term ->
                Regex("\\b${Regex.escape(term)}\\w*").containsMatchIn(fullLower)
            }.toSet()

            val titleHits = queryTerms.count { term ->
                Regex("\\b${Regex.escape(term)}\\w*").containsMatchIn(titleLower)
            }
            val coverage = if (queryTerms.isNotEmpty()) matched.size.toDouble() / queryTerms.size else 0.0
            val phraseBonus = if (exactPhrase != null && fullLower.contains(exactPhrase)) 6.0 else 0.0
            val encyclopediaBonus = if (isEncyclopediaSource(article.sourceName)) 2.0 else 0.0
            val ageHours = ((nowMillis - article.publishedAt).coerceAtLeast(0L)) / (1000.0 * 3600.0)
            val recencyBoost = 1.0 + 0.35 * exp(-ageHours / 72.0)

            val composite = (bm25Score.coerceAtLeast(0.1) + titleHits * 3.0 + coverage * 5.0 + phraseBonus + encyclopediaBonus) * recencyBoost
            return ScoredArticle(article, composite, matched, coverage)
        }

        /**
         * Strict relevance filter preventing single-word-overlap news hijacks.
         */
        internal fun isArticleStrictlyRelevant(
            scored: ScoredArticle,
            queryTerms: List<String>,
            exactPhrase: String?,
            article: Article
        ): Boolean {
            if (queryTerms.isEmpty()) return false
            val titleLower = article.title.lowercase(Locale.US)
            val fullLower = "$titleLower ${article.summary} ${article.content}".lowercase(Locale.US)

            if (exactPhrase != null && fullLower.contains(exactPhrase)) {
                return true
            }

            return when (queryTerms.size) {
                1 -> {
                    val term = queryTerms.first()
                    val wordRegex = Regex("\\b${Regex.escape(term)}\\w*")
                    val inTitle = wordRegex.containsMatchIn(titleLower)
                    val totalOccurrences = wordRegex.findAll(fullLower).count()
                    inTitle || totalOccurrences >= 2
                }
                else -> {
                    // Require at least 2 distinct meaningful terms AND >= 65% query coverage
                    scored.matchedTerms.size >= 2 && scored.coverage >= 0.65
                }
            }
        }
    }
}
