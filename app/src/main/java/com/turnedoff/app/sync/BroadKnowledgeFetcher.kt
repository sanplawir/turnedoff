package com.turnedoff.app.sync

import com.turnedoff.app.ai.LocalRagSearchEngine
import com.turnedoff.app.ai.QueryIntent
import com.turnedoff.app.data.Article
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.security.UrlSecurityValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Fetches broad HTTPS-only knowledge from Wikipedia, DuckDuckGo Instant Answers,
 * and (strictly for news intent) Google News RSS when online.
 * Validates every returned item for strict relevance before saving to the offline vault
 * so off-topic keyword-adjacent articles never pollute answers.
 */
class BroadKnowledgeFetcher {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun fetchBroadKnowledge(
        query: String,
        intent: QueryIntent = LocalRagSearchEngine.classifyIntent(query),
        includeNews: Boolean = (intent == QueryIntent.NEWS_BRIEFING)
    ): List<Article> = withContext(Dispatchers.IO) {
        val cleaned = query.trim()
        if (cleaned.length < 2) return@withContext emptyList()
        val now = System.currentTimeMillis()
        val detectedCategory = LocalRagSearchEngine.detectCategory(cleaned) ?: FeedCategory.CUSTOM
        val queryTerms = LocalRagSearchEngine.extractSearchTerms(cleaned)
        if (queryTerms.isEmpty() && !includeNews) return@withContext emptyList()

        // Hard overall timeout so slow/captive Wi-Fi NEVER stalls voice or chat answers
        withTimeoutOrNull(4500L) {
            coroutineScope {
                val wikiJob = async {
                    runCatching { fetchWikipediaArticles(cleaned, queryTerms, detectedCategory, now) }
                        .getOrDefault(emptyList())
                }
                val ddgJob = async {
                    runCatching { fetchDuckDuckGoInstant(cleaned, queryTerms, detectedCategory, now) }
                        .getOrDefault(emptyList())
                }
                val newsJob = async {
                    // Only query Google News RSS when the user actually has news/current-events intent!
                    if (includeNews) {
                        runCatching { fetchGoogleNewsSearch(cleaned, queryTerms, detectedCategory, now) }
                            .getOrDefault(emptyList())
                    } else emptyList()
                }

                val combined = mutableListOf<Article>()
                combined.addAll(ddgJob.await())
                combined.addAll(wikiJob.await())
                combined.addAll(newsJob.await())
                combined.distinctBy { it.contentHash }.take(5)
            }
        } ?: emptyList()
    }

    private suspend fun fetchWikipediaArticles(
        query: String,
        queryTerms: List<String>,
        category: FeedCategory,
        now: Long
    ): List<Article> = coroutineScope {
        val searchTerms = queryTerms.joinToString(" ").ifBlank { query }
        val encoded = URLEncoder.encode(searchTerms, "UTF-8")
        val searchUrl = "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encoded&format=json&utf8=1&srlimit=3"
        val searchJson = downloadHttpsCapped(searchUrl) ?: return@coroutineScope emptyList()
        val titles = parseWikipediaSearchTitles(searchJson)
        if (titles.isEmpty()) return@coroutineScope emptyList()

        // Fetch summaries concurrently instead of sequentially for fast Wi-Fi responses
        titles.take(2).map { title ->
            async(Dispatchers.IO) {
                val encodedTitle = URLEncoder.encode(title.replace(' ', '_'), "UTF-8")
                val summaryUrl = "https://en.wikipedia.org/api/rest_v1/page/summary/$encodedTitle"
                val summaryJson = downloadHttpsCapped(summaryUrl) ?: return@async null
                val parsed = parseWikipediaSummary(summaryJson, category, now) ?: return@async null
                if (isRelevantToTerms(parsed, queryTerms)) parsed else null
            }
        }.awaitAll().filterNotNull()
    }

    private fun fetchDuckDuckGoInstant(
        query: String,
        queryTerms: List<String>,
        category: FeedCategory,
        now: Long
    ): List<Article> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://api.duckduckgo.com/?q=$encoded&format=json&no_html=1&skip_disambig=1"
        val json = downloadHttpsCapped(url) ?: return emptyList()
        val parsed = parseDuckDuckGoJson(json, query, category, now) ?: return emptyList()
        return if (isRelevantToTerms(parsed, queryTerms)) listOf(parsed) else emptyList()
    }

    private fun fetchGoogleNewsSearch(
        query: String,
        queryTerms: List<String>,
        category: FeedCategory,
        now: Long
    ): List<Article> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://news.google.com/rss/search?q=$encoded&hl=en-US&gl=US&ceid=US:en"
        val xml = downloadHttpsCapped(url) ?: return emptyList()
        return runCatching {
            RssParser.parse(
                xmlContent = xml,
                feedId = 0L,
                sourceName = "News Search",
                category = category,
                nowMillis = now
            ).filter { queryTerms.isEmpty() || isRelevantToTerms(it, queryTerms) }
                .take(3)
        }.getOrDefault(emptyList())
    }

    private fun downloadHttpsCapped(url: String): String? {
        val check = UrlSecurityValidator.validateHttpsUrl(url)
        if (!check.isValid || check.normalizedUrl == null) return null
        return runCatching {
            val req = Request.Builder()
                .url(check.normalizedUrl)
                .header("User-Agent", "turnedoff-jarvis/1.1 (+https://sanplawir.github.io/turnedoff/)")
                .header("Accept", "application/json, application/rss+xml, application/xml, text/xml")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val finalCheck = UrlSecurityValidator.validateHttpsUrl(resp.request.url.toString())
                if (!finalCheck.isValid) return@runCatching null
                val body = resp.body ?: return@runCatching null
                val out = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > MAX_RESPONSE_BYTES) {
                            out.write(buf, 0, read - (total - MAX_RESPONSE_BYTES))
                            break
                        }
                        out.write(buf, 0, read)
                    }
                }
                out.toString("UTF-8")
            }
        }.getOrNull()
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 512 * 1024

        fun isRelevantToTerms(article: Article, queryTerms: List<String>): Boolean {
            if (queryTerms.isEmpty()) return true
            val titleLower = article.title.lowercase(Locale.US)
            val fullLower = "$titleLower ${article.summary} ${article.content}".lowercase(Locale.US)

            if (queryTerms.size == 1) {
                val r = Regex("\\b${Regex.escape(queryTerms.first())}\\w*")
                return r.containsMatchIn(titleLower) || r.findAll(fullLower).count() >= 2
            }

            val hits = queryTerms.count { term ->
                Regex("\\b${Regex.escape(term)}\\w*").containsMatchIn(fullLower)
            }
            val coverage = hits.toDouble() / queryTerms.size
            return hits >= 2 && coverage >= 0.60
        }

        fun parseWikipediaSearchTitles(jsonText: String): List<String> {
            return runCatching {
                val root = JSONObject(jsonText)
                val queryObj = root.optJSONObject("query") ?: return@runCatching emptyList()
                val arr = queryObj.optJSONArray("search") ?: return@runCatching emptyList()
                val out = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val title = arr.optJSONObject(i)?.optString("title", "")?.trim().orEmpty()
                    if (title.isNotBlank()) out.add(title)
                }
                out
            }.getOrDefault(emptyList())
        }

        fun parseWikipediaSummary(jsonText: String, category: FeedCategory, nowMillis: Long): Article? {
            return runCatching {
                val obj = JSONObject(jsonText)
                val type = obj.optString("type", "")
                if (type.equals("disambiguation", ignoreCase = true)) return@runCatching null

                val title = obj.optString("title", "").trim()
                val extract = obj.optString("extract", "").trim()
                val description = obj.optString("description", "").trim()
                val pageUrl = obj.optJSONObject("content_urls")
                    ?.optJSONObject("desktop")
                    ?.optString("page", "")
                    ?.trim()
                    .orEmpty()

                if (title.isBlank() || extract.length < 30) return@runCatching null
                val fullContent = if (description.isNotBlank() && !extract.contains(description, ignoreCase = true)) {
                    "$description. $extract"
                } else {
                    extract
                }
                val hashInput = "wiki|${title.lowercase(Locale.US)}"
                Article(
                    feedId = 0L,
                    title = title,
                    summary = HtmlSanitizer.summarizeSnippet(fullContent, 320),
                    content = fullContent.take(5000),
                    url = pageUrl,
                    sourceName = "Wikipedia",
                    category = category,
                    publishedAt = nowMillis,
                    syncedAt = nowMillis,
                    contentHash = UrlSecurityValidator.sha256Hex(hashInput)
                )
            }.getOrNull()
        }

        fun parseDuckDuckGoJson(jsonText: String, query: String, category: FeedCategory, nowMillis: Long): Article? {
            return runCatching {
                val obj = JSONObject(jsonText)
                val heading = obj.optString("Heading", "").trim()
                val abstractText = obj.optString("AbstractText", "").trim()
                val answer = obj.optString("Answer", "").trim()
                val definition = obj.optString("Definition", "").trim()
                val source = obj.optString("AbstractSource", "").trim().ifBlank { "DuckDuckGo" }
                val url = obj.optString("AbstractURL", "").trim()

                val body = listOf(answer, abstractText, definition)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString("\n\n")
                    .trim()

                if (body.length < 15) return@runCatching null
                val title = heading.ifBlank { query.replaceFirstChar { it.uppercase(Locale.US) } }
                val hashInput = "ddg|${title.lowercase(Locale.US)}|${body.take(80).lowercase(Locale.US)}"
                Article(
                    feedId = 0L,
                    title = title,
                    summary = HtmlSanitizer.summarizeSnippet(body, 320),
                    content = body.take(4000),
                    url = url,
                    sourceName = source,
                    category = category,
                    publishedAt = nowMillis,
                    syncedAt = nowMillis,
                    contentHash = UrlSecurityValidator.sha256Hex(hashInput)
                )
            }.getOrNull()
        }
    }
}
