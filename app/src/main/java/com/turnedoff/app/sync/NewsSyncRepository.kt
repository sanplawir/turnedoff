package com.turnedoff.app.sync

import android.content.Context
import com.turnedoff.app.ai.LocalRagSearchEngine
import com.turnedoff.app.ai.OnDeviceLlmEngine
import com.turnedoff.app.data.AppPreferences
import com.turnedoff.app.data.Article
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.data.FeedSource
import com.turnedoff.app.data.MessageRole
import com.turnedoff.app.data.QueueStatus
import com.turnedoff.app.data.SyncStats
import com.turnedoff.app.data.TurnedOffDatabase
import com.turnedoff.app.security.UrlSecurityValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

data class CustomSourceAddResult(
    val feedAdded: Boolean,
    val displayName: String,
    val articlesSaved: Int,
    val savedAsWebpage: Boolean
)

class NewsSyncRepository(
    private val context: Context,
    private val db: TurnedOffDatabase,
    private val prefs: AppPreferences,
    private val ragEngine: LocalRagSearchEngine,
    private val llmEngine: OnDeviceLlmEngine,
    private val broadKnowledgeFetcher: BroadKnowledgeFetcher = BroadKnowledgeFetcher()
) {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun syncAllEnabledFeedsAndQueue(
        onProgress: ((completed: Int, total: Int, currentFeed: String) -> Unit)? = null
    ): SyncStats = withContext(Dispatchers.IO) {
        val enabledFeeds = db.getEnabledFeeds()
        val now = System.currentTimeMillis()
        var succeeded = 0
        var totalInserted = 0
        var completed = 0
        val errors = mutableListOf<String>()

        val semaphore = Semaphore(4)
        coroutineScope {
            val jobs = enabledFeeds.map { feed ->
                async {
                    semaphore.withPermit {
                        val result = fetchFeed(feed, now)
                        synchronized(errors) {
                            completed++
                            onProgress?.invoke(completed, enabledFeeds.size, feed.name)
                            if (result.isSuccess) {
                                succeeded++
                                totalInserted += result.getOrDefault(0)
                            } else {
                                errors.add("${feed.name}: ${result.exceptionOrNull()?.message ?: "Error"}")
                            }
                        }
                    }
                }
            }
            jobs.awaitAll()
        }

        val retentionDays = prefs.settings.value.retentionDays
        val pruned = db.pruneExpiredArticles(retentionDays)

        val queuedAnswered = processPendingQueueInternal()

        if (succeeded > 0 || queuedAnswered > 0) {
            prefs.setLastSyncTimestamp(System.currentTimeMillis())
        }

        SyncStats(
            feedsAttempted = enabledFeeds.size,
            feedsSucceeded = succeeded,
            newArticlesSaved = totalInserted,
            expiredArticlesRemoved = pruned,
            queuedAnswered = queuedAnswered,
            syncedAt = System.currentTimeMillis(),
            errorSummary = if (succeeded == 0 && enabledFeeds.isNotEmpty()) {
                errors.firstOrNull() ?: "Unable to reach feeds. Check your internet connection."
            } else null
        )
    }

    suspend fun testAndAddCustomFeed(
        name: String,
        rawUrl: String,
        category: FeedCategory
    ): Result<CustomSourceAddResult> = withContext(Dispatchers.IO) {
        try {
            val normalizedInput = normalizeUserUrl(rawUrl)
            val validation = UrlSecurityValidator.validateHttpsUrl(normalizedInput)
            if (!validation.isValid || validation.normalizedUrl == null) {
                return@withContext Result.failure(
                    IllegalArgumentException(validation.error ?: "Please enter a valid public HTTPS URL.")
                )
            }
            val safeUrl: String = validation.normalizedUrl
            val downloaded = downloadTextCapped(safeUrl)
                .getOrElse { return@withContext Result.failure(it) }

            val fallbackName = name.trim().ifBlank { deriveNameFromUrl(safeUrl) }
            val now = System.currentTimeMillis()

            // 1. Try parsing the URL directly as RSS / Atom XML (crash-safe)
            var feedUrlToSave: String = safeUrl
            var parsedArticles = runCatching {
                RssParser.parse(downloaded, feedId = 0L, sourceName = fallbackName, category = category, nowMillis = now)
            }.getOrDefault(emptyList())

            // 2. If it's an HTML webpage, check for RSS/Atom <link rel="alternate"> autodiscovery
            if (parsedArticles.isEmpty()) {
                val discoveredLinks = extractHtmlFeedLinks(downloaded, safeUrl).take(3)
                for (feedLink in discoveredLinks) {
                    val feedXml = downloadTextCapped(feedLink).getOrNull() ?: continue
                    val candidateArticles = runCatching {
                        RssParser.parse(feedXml, feedId = 0L, sourceName = fallbackName, category = category, nowMillis = now)
                    }.getOrDefault(emptyList())
                    if (candidateArticles.isNotEmpty()) {
                        feedUrlToSave = feedLink
                        parsedArticles = candidateArticles
                        break
                    }
                }
            }

            // 3. If RSS/Atom articles were found, save as a custom synced feed
            if (parsedArticles.isNotEmpty()) {
                val feedId = db.addCustomFeed(fallbackName, feedUrlToSave, category)
                if (feedId == -1L) {
                    // Already added: still refresh its cached articles gracefully
                    val existing = db.getAllFeeds().firstOrNull { it.url.equals(feedUrlToSave, ignoreCase = true) }
                    if (existing != null) {
                        val inserted = db.upsertArticles(parsedArticles.map { it.copy(feedId = existing.id) })
                        db.updateFeedFetchResult(existing.id, now, null)
                        prefs.setLastSyncTimestamp(now)
                        return@withContext Result.success(
                            CustomSourceAddResult(
                                feedAdded = true,
                                displayName = existing.name,
                                articlesSaved = inserted,
                                savedAsWebpage = false
                            )
                        )
                    }
                    return@withContext Result.failure(IllegalArgumentException("This feed URL is already added."))
                }
                val linkedArticles = parsedArticles.map { it.copy(feedId = feedId) }
                val inserted = db.upsertArticles(linkedArticles)
                db.updateFeedFetchResult(feedId, now, null)
                prefs.setLastSyncTimestamp(now)
                return@withContext Result.success(
                    CustomSourceAddResult(
                        feedAdded = true,
                        displayName = fallbackName,
                        articlesSaved = inserted,
                        savedAsWebpage = false
                    )
                )
            }

            // 4. Not an RSS/Atom feed -> save the webpage itself directly into the Offline Knowledge Vault!
            val pageArticle = extractWebpageArticle(
                html = downloaded,
                url = safeUrl,
                preferredName = name.trim(),
                category = category,
                nowMillis = now
            ) ?: return@withContext Result.failure(
                IllegalArgumentException("No readable RSS feed or webpage text was found at that URL.")
            )

            db.upsertArticles(listOf(pageArticle))
            prefs.setLastSyncTimestamp(now)
            Result.success(
                CustomSourceAddResult(
                    feedAdded = false,
                    displayName = pageArticle.title,
                    articlesSaved = 1,
                    savedAsWebpage = true
                )
            )
        } catch (t: Throwable) {
            Result.failure(
                IllegalStateException(t.message?.takeIf { it.isNotBlank() } ?: "Could not load that URL safely.", t)
            )
        }
    }

    suspend fun flushQueuedQueries(): Int = withContext(Dispatchers.IO) {
        val count = processPendingQueueInternal()
        if (count > 0) {
            prefs.setLastSyncTimestamp(System.currentTimeMillis())
        }
        count
    }

    private suspend fun fetchFeed(feed: FeedSource, now: Long): Result<Int> {
        val validation = UrlSecurityValidator.validateHttpsUrl(feed.url)
        if (!validation.isValid || validation.normalizedUrl == null) {
            db.updateFeedFetchResult(feed.id, now, validation.error)
            return Result.failure(IllegalArgumentException(validation.error))
        }
        val xmlResult = downloadTextCapped(validation.normalizedUrl)
        if (xmlResult.isFailure) {
            val err = xmlResult.exceptionOrNull()?.message ?: "Network error"
            db.updateFeedFetchResult(feed.id, now, err)
            return Result.failure(xmlResult.exceptionOrNull()!!)
        }

        return try {
            val articles = RssParser.parse(
                xmlContent = xmlResult.getOrThrow(),
                feedId = feed.id,
                sourceName = feed.name,
                category = feed.category,
                nowMillis = now
            )
            val inserted = db.upsertArticles(articles)
            db.updateFeedFetchResult(feed.id, now, null)
            Result.success(inserted)
        } catch (t: Throwable) {
            db.updateFeedFetchResult(feed.id, now, "Parse error: ${t.message}")
            Result.failure(t)
        }
    }

    private suspend fun processPendingQueueInternal(): Int {
        val pending = db.getPendingQueuedQueries()
        if (pending.isEmpty()) return 0

        var answeredCount = 0
        var firstAnsweredQuery = ""
        val settings = prefs.settings.value

        for (item in pending) {
            db.updateQueuedQueryStatus(item.id, QueueStatus.FETCHING)
            try {
                // Fetch verified broad online knowledge (news RSS only when news intent applies)
                val queryIntent = LocalRagSearchEngine.classifyIntent(item.query)
                val fetched = broadKnowledgeFetcher.fetchBroadKnowledge(
                    query = item.query,
                    intent = queryIntent,
                    includeNews = queryIntent == com.turnedoff.app.ai.QueryIntent.NEWS_BRIEFING
                )
                if (fetched.isNotEmpty()) {
                    db.upsertArticles(fetched)
                }

                val retrieval = ragEngine.retrieve(item.query, limit = 5)
                val response = llmEngine.answerWithRag(
                    userQuery = item.query,
                    retrieval = retrieval,
                    totalCachedArticles = db.getArticleCount(),
                    lastSyncTimestamp = System.currentTimeMillis(),
                    activeModelPath = settings.activeModelPath,
                    activeModelName = settings.activeModelName,
                    maxTokens = settings.maxTokens,
                    isOnline = true,
                    justLearnedOnline = fetched.isNotEmpty()
                )

                db.updateQueuedQueryStatus(
                    id = item.id,
                    status = QueueStatus.COMPLETED,
                    answer = response.answer,
                    citations = response.citations
                )

                // Also post the answered result straight into the user's offline chat history
                db.insertChatMessage(
                    ChatMessage(
                        role = MessageRole.ASSISTANT,
                        content = "Queued answer ready for \"${item.query}\":\n\n${response.answer}",
                        citations = response.citations,
                        engineUsed = "${response.engineUsed} · Synced",
                        timestamp = System.currentTimeMillis()
                    )
                )

                if (answeredCount == 0) firstAnsweredQuery = item.query
                answeredCount++
            } catch (t: Throwable) {
                db.updateQueuedQueryStatus(
                    id = item.id,
                    status = QueueStatus.FAILED,
                    errorMessage = t.message ?: "Failed to sync question"
                )
            }
        }

        if (answeredCount > 0) {
            NotificationHelper.notifyQueuedAnswersReady(context, answeredCount, firstAnsweredQuery)
        }
        return answeredCount
    }

    private fun downloadTextCapped(httpsUrl: String): Result<String> {
        return try {
            val request = Request.Builder()
                .url(httpsUrl)
                .header("User-Agent", "turnedoff-android/1.3 (+offline-first-knowledge)")
                .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml, text/html;q=0.9, */*;q=0.5")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IllegalStateException("HTTP ${response.code}"))
                }
                // Re-verify final redirected URL is still HTTPS & non-private
                val finalUrl = response.request.url.toString()
                val redirectCheck = UrlSecurityValidator.validateHttpsUrl(finalUrl)
                if (!redirectCheck.isValid) {
                    return Result.failure(SecurityException(redirectCheck.error ?: "Unsafe redirect blocked"))
                }

                val body = response.body ?: return Result.failure(IllegalStateException("Empty body"))
                val out = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > MAX_FEED_BYTES) {
                            out.write(buf, 0, read - (total - MAX_FEED_BYTES))
                            break
                        }
                        out.write(buf, 0, read)
                    }
                }
                Result.success(out.toString("UTF-8"))
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    companion object {
        private const val MAX_FEED_BYTES = 2 * 1024 * 1024 // 2 MB strict safety cap per feed
        private val linkTagRegex = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val attrRegex = Regex("([a-zA-Z0-9_-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))")
        private val titleTagRegex = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
        private val headTagRegex = Regex("<head[^>]*>[\\s\\S]*?</head>", RegexOption.IGNORE_CASE)
        private val chromeTagRegex = Regex("<(nav|header|footer|aside|form|svg)[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE)

        fun normalizeUserUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            return if (!trimmed.contains("://")) "https://$trimmed" else trimmed
        }

        fun deriveNameFromUrl(url: String): String {
            val host = runCatching { URI(url).host }.getOrNull().orEmpty()
                .removePrefix("www.")
                .trim()
            return host.ifBlank { "Saved Source" }
        }

        fun extractHtmlFeedLinks(html: String, baseUrl: String): List<String> {
            if (html.isBlank()) return emptyList()
            val baseUri = runCatching { URI(baseUrl) }.getOrNull() ?: return emptyList()
            val results = linkedSetOf<String>()

            for (match in linkTagRegex.findAll(html.take(64_000))) {
                val tag = match.value
                val attrs = mutableMapOf<String, String>()
                for (attrMatch in attrRegex.findAll(tag)) {
                    val key = attrMatch.groupValues[1].lowercase(Locale.US)
                    val value = attrMatch.groupValues[2]
                        .ifEmpty { attrMatch.groupValues[3] }
                        .ifEmpty { attrMatch.groupValues[4] }
                    attrs[key] = value.trim()
                }
                val rel = attrs["rel"].orEmpty().lowercase(Locale.US)
                val type = attrs["type"].orEmpty().lowercase(Locale.US)
                val href = attrs["href"].orEmpty()
                if (href.isBlank()) continue

                val isFeedLink = rel.contains("alternate") &&
                    (type.contains("rss+xml") || type.contains("atom+xml") || type == "text/xml" || type == "application/xml")
                if (!isFeedLink) continue

                val resolved = runCatching { baseUri.resolve(href).toString() }.getOrNull() ?: continue
                val validated = UrlSecurityValidator.validateHttpsUrl(resolved)
                if (validated.isValid && validated.normalizedUrl != null) {
                    results += validated.normalizedUrl
                }
            }
            return results.toList()
        }

        fun extractWebpageArticle(
            html: String,
            url: String,
            preferredName: String,
            category: FeedCategory,
            nowMillis: Long = System.currentTimeMillis()
        ): Article? {
            if (html.isBlank()) return null
            val rawTitle = titleTagRegex.find(html)?.groupValues?.getOrNull(1)
            val cleanTitle = HtmlSanitizer.toPlainText(rawTitle, maxLength = 240)
                .ifBlank { preferredName.ifBlank { deriveNameFromUrl(url) } }

            val bodyOnly = html
                .replace(headTagRegex, " ")
                .replace(chromeTagRegex, " ")
            val cleanBody = HtmlSanitizer.toPlainText(bodyOnly, maxLength = 8000)
                .ifBlank { HtmlSanitizer.toPlainText(html, maxLength = 8000) }
            if (cleanBody.length < 24) return null

            val sourceName = preferredName.ifBlank { deriveNameFromUrl(url) }
            val summary = HtmlSanitizer.summarizeSnippet(cleanBody, maxChars = 320)
            val hashInput = "${cleanTitle.lowercase(Locale.US)}|${url.lowercase(Locale.US)}"

            return Article(
                feedId = 0L,
                title = cleanTitle,
                summary = summary,
                content = cleanBody,
                url = url,
                sourceName = sourceName,
                category = category,
                publishedAt = nowMillis,
                syncedAt = nowMillis,
                contentHash = UrlSecurityValidator.sha256Hex(hashInput)
            )
        }
    }
}
