package com.turnedoff.app.sync

import android.content.Context
import com.turnedoff.app.ai.LocalRagSearchEngine
import com.turnedoff.app.ai.OnDeviceLlmEngine
import com.turnedoff.app.data.AppPreferences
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
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class NewsSyncRepository(
    private val context: Context,
    private val db: TurnedOffDatabase,
    private val prefs: AppPreferences,
    private val ragEngine: LocalRagSearchEngine,
    private val llmEngine: OnDeviceLlmEngine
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

    suspend fun testAndAddCustomFeed(name: String, rawUrl: String, category: FeedCategory): Result<Int> =
        withContext(Dispatchers.IO) {
            val validation = UrlSecurityValidator.validateHttpsUrl(rawUrl)
            if (!validation.isValid || validation.normalizedUrl == null) {
                return@withContext Result.failure(IllegalArgumentException(validation.error ?: "Invalid HTTPS URL"))
            }
            val safeUrl = validation.normalizedUrl
            val xml = downloadTextCapped(safeUrl)
                .getOrElse { return@withContext Result.failure(it) }
            val parsed = RssParser.parse(xml, feedId = 0L, sourceName = name.ifBlank { "Custom Feed" }, category = category)
            if (parsed.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("No RSS or Atom articles found at that URL."))
            }

            val feedId = db.addCustomFeed(name.ifBlank { "Custom Feed" }, safeUrl, category)
            if (feedId == -1L) {
                return@withContext Result.failure(IllegalArgumentException("This feed URL is already added."))
            }
            val linkedArticles = parsed.map { it.copy(feedId = feedId) }
            val inserted = db.upsertArticles(linkedArticles)
            db.updateFeedFetchResult(feedId, System.currentTimeMillis(), null)
            prefs.setLastSyncTimestamp(System.currentTimeMillis())
            Result.success(inserted)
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
                // Fetch targeted public Google News RSS coverage for the queued topic
                val encoded = URLEncoder.encode(item.query, "UTF-8")
                val searchUrl = "https://news.google.com/rss/search?q=$encoded&hl=en-US&gl=US&ceid=US:en"
                val xmlResult = downloadTextCapped(searchUrl)
                if (xmlResult.isSuccess) {
                    val fetched = RssParser.parse(
                        xmlContent = xmlResult.getOrThrow(),
                        feedId = 0L,
                        sourceName = "News Search",
                        category = LocalRagSearchEngine.detectCategory(item.query) ?: FeedCategory.WORLD
                    )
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
                    maxTokens = settings.maxTokens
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
                .header("User-Agent", "turnedoff-android/1.0 (+offline-first-rss)")
                .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml")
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
    }
}
