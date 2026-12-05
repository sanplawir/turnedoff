package com.turnedoff.app

import com.turnedoff.app.ai.LocalRagSearchEngine
import com.turnedoff.app.ai.OfflineSynthesizer
import com.turnedoff.app.ai.QueryIntent
import com.turnedoff.app.ai.RagRetrievalResult
import com.turnedoff.app.ai.ScoredArticle
import com.turnedoff.app.data.Article
import com.turnedoff.app.data.FeedCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RagAndSynthesizerTest {

    @Test
    fun sanitizesFtsQueriesAndExtractsMeaningfulTerms() {
        val terms = LocalRagSearchEngine.extractSearchTerms("What happened with NASA's Artemis-2 launch?! \"today\"")
        assertTrue(terms.contains("nasa"))
        assertTrue(terms.contains("artemis"))
        assertTrue(terms.contains("launch"))

        val fts = LocalRagSearchEngine.buildFtsQuery(terms)
        assertFalse(fts.contains("?"))
        assertFalse(fts.contains("!"))
        assertTrue(fts.contains("\"nasa\"*"))
    }

    @Test
    fun classifiesNewsDeepReasoningAndFactualIntentsAccurately() {
        assertEquals(QueryIntent.NEWS_BRIEFING, LocalRagSearchEngine.classifyIntent("Summarize today's news"))
        assertEquals(QueryIntent.NEWS_BRIEFING, LocalRagSearchEngine.classifyIntent("What is the latest in tech?"))
        assertEquals(QueryIntent.DEEP_REASONING, LocalRagSearchEngine.classifyIntent("Why do people procrastinate?"))
        assertEquals(QueryIntent.DEEP_REASONING, LocalRagSearchEngine.classifyIntent("How does gravity bend light?"))
        assertEquals(QueryIntent.DEEP_REASONING, LocalRagSearchEngine.classifyIntent("Explain the difference between TCP and UDP"))
        assertEquals(QueryIntent.FACTUAL_TOPIC, LocalRagSearchEngine.classifyIntent("Photosynthesis"))

        assertEquals(FeedCategory.TECH, LocalRagSearchEngine.detectCategory("Latest in technology and AI chips"))
        assertEquals(FeedCategory.SPORTS, LocalRagSearchEngine.detectCategory("Who won the football championship?"))
        assertTrue(LocalRagSearchEngine.isBroadSummaryIntent("Summarize today's news"))
    }

    @Test
    fun rejectsSingleWordOverlapIrrelevantArticles() {
        val unrelatedNews = Article(
            id = 99L,
            feedId = 1L,
            title = "City Installs New LED Street Light Along Downtown Bridge",
            summary = "Local officials say the new LED fixtures reduce electricity bills.",
            content = "Local officials upgraded street lighting across downtown intersections.",
            url = "https://example.com/street-light",
            sourceName = "BBC World News",
            category = FeedCategory.WORLD,
            publishedAt = System.currentTimeMillis(),
            syncedAt = System.currentTimeMillis(),
            contentHash = "light-news"
        )
        val queryTerms = LocalRagSearchEngine.extractSearchTerms("How does gravity bend light?")
        val scored = LocalRagSearchEngine.scoreArticleRelevance(
            article = unrelatedNews,
            queryTerms = queryTerms,
            exactPhrase = queryTerms.take(3).joinToString(" "),
            bm25Score = 9.0,
            nowMillis = System.currentTimeMillis()
        )
        assertFalse(
            "Single-word overlap ('light') must NOT pass strict relevance filter",
            LocalRagSearchEngine.isArticleStrictlyRelevant(scored, queryTerms, null, unrelatedNews)
        )
    }

    @Test
    fun enforcesAntiHallucinationAndQueuePromptWhenNoMatch() {
        val emptyRetrieval = RagRetrievalResult(
            scoredArticles = emptyList(),
            queryTerms = listOf("quantum", "potato"),
            intent = QueryIntent.FACTUAL_TOPIC,
            isBroadDigest = false,
            detectedCategory = null,
            hasStrongMatch = false
        )
        val result = OfflineSynthesizer.synthesize(
            userQuery = "quantum potato",
            retrieval = emptyRetrieval,
            totalCachedArticles = 42,
            lastSyncTimestamp = System.currentTimeMillis() - 600_000L
        )
        assertTrue(result.canQueue)
        assertTrue(result.citations.isEmpty())
        assertTrue(result.answer.contains("Queue for Next Sync"))
    }

    @Test
    fun synthesizesCitedGroundedAnswerFromCachedArticles() {
        val article = Article(
            id = 7L,
            feedId = 1L,
            title = "Open-Weight Mobile AI Reaches 30 Tokens Per Second",
            summary = "New quantized LiteRT models run smoothly on mid-range Android devices.",
            content = "New quantized LiteRT models run smoothly on mid-range Android devices. Engineers reduced memory bandwidth by 40 percent using 8-bit KV caching.",
            url = "https://example.com/mobile-ai",
            sourceName = "Ars Technica",
            category = FeedCategory.TECH,
            publishedAt = System.currentTimeMillis() - 3_600_000L,
            syncedAt = System.currentTimeMillis() - 1_800_000L,
            contentHash = "abc123"
        )
        val retrieval = RagRetrievalResult(
            scoredArticles = listOf(ScoredArticle(article, 12.5, setOf("mobile", "litert"), 1.0)),
            queryTerms = listOf("mobile", "litert"),
            intent = QueryIntent.NEWS_BRIEFING,
            isBroadDigest = false,
            detectedCategory = FeedCategory.TECH,
            hasStrongMatch = true
        )
        val result = OfflineSynthesizer.synthesize(
            userQuery = "What's new with mobile LiteRT?",
            retrieval = retrieval,
            totalCachedArticles = 25,
            lastSyncTimestamp = System.currentTimeMillis() - 1_800_000L
        )
        assertFalse(result.canQueue)
        assertEquals(1, result.citations.size)
        assertEquals(7L, result.citations[0].articleId)
        assertTrue(result.answer.contains("[1]"))
        assertTrue(result.answer.contains("Ars Technica"))
    }
}
