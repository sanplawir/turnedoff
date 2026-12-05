package com.turnedoff.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class TurnedOffDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appContext = context.applicationContext
    @Volatile
    private var fts5Available: Boolean? = null

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE feeds (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                url TEXT NOT NULL UNIQUE,
                category TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                is_custom INTEGER NOT NULL DEFAULT 0,
                last_fetched_at INTEGER NOT NULL DEFAULT 0,
                last_error TEXT
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE articles (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                feed_id INTEGER NOT NULL DEFAULT 0,
                title TEXT NOT NULL,
                summary TEXT NOT NULL,
                content TEXT NOT NULL,
                url TEXT NOT NULL,
                source_name TEXT NOT NULL,
                category TEXT NOT NULL,
                published_at INTEGER NOT NULL,
                synced_at INTEGER NOT NULL,
                content_hash TEXT NOT NULL UNIQUE
            )
            """.trimIndent()
        )

        db.execSQL("CREATE INDEX idx_articles_published ON articles(published_at DESC)")
        db.execSQL("CREATE INDEX idx_articles_synced ON articles(synced_at DESC)")
        db.execSQL("CREATE INDEX idx_articles_category ON articles(category)")

        createFtsIndexIfSupported(db)

        db.execSQL(
            """
            CREATE TABLE chat_messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                citations_json TEXT NOT NULL DEFAULT '[]',
                engine_used TEXT NOT NULL DEFAULT '',
                timestamp INTEGER NOT NULL,
                can_queue INTEGER NOT NULL DEFAULT 0,
                queued_query TEXT
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE queued_queries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                query TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'PENDING',
                created_at INTEGER NOT NULL,
                completed_at INTEGER NOT NULL DEFAULT 0,
                answer TEXT,
                citations_json TEXT NOT NULL DEFAULT '[]',
                error_message TEXT
            )
            """.trimIndent()
        )

        seedDefaultFeeds(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Future schema migrations will be handled incrementally here.
    }

    private fun createFtsIndexIfSupported(db: SQLiteDatabase) {
        try {
            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS articles_fts USING fts5(
                    title,
                    summary,
                    content,
                    source_name,
                    category,
                    content='articles',
                    content_rowid='id',
                    tokenize='porter unicode61'
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS articles_ai AFTER INSERT ON articles BEGIN
                    INSERT INTO articles_fts(rowid, title, summary, content, source_name, category)
                    VALUES (new.id, new.title, new.summary, new.content, new.source_name, new.category);
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS articles_ad AFTER DELETE ON articles BEGIN
                    INSERT INTO articles_fts(articles_fts, rowid, title, summary, content, source_name, category)
                    VALUES ('delete', old.id, old.title, old.summary, old.content, old.source_name, old.category);
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS articles_au AFTER UPDATE ON articles BEGIN
                    INSERT INTO articles_fts(articles_fts, rowid, title, summary, content, source_name, category)
                    VALUES ('delete', old.id, old.title, old.summary, old.content, old.source_name, old.category);
                    INSERT INTO articles_fts(rowid, title, summary, content, source_name, category)
                    VALUES (new.id, new.title, new.summary, new.content, new.source_name, new.category);
                END
                """.trimIndent()
            )
            fts5Available = true
        } catch (_: Exception) {
            fts5Available = false
        }
    }

    private fun hasFts5(db: SQLiteDatabase): Boolean {
        fts5Available?.let { return it }
        val exists = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='articles_fts'",
            null
        ).use { it.moveToFirst() }
        fts5Available = exists
        return exists
    }

    private fun seedDefaultFeeds(db: SQLiteDatabase) {
        for (feed in DefaultFeeds.curatedFeeds) {
            val values = ContentValues().apply {
                put("name", feed.name)
                put("url", feed.url)
                put("category", feed.category.name)
                put("enabled", if (feed.enabled) 1 else 0)
                put("is_custom", 0)
                put("last_fetched_at", 0L)
            }
            db.insertWithOnConflict("feeds", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    // --- Feeds ---

    fun getAllFeeds(): List<FeedSource> {
        val list = mutableListOf<FeedSource>()
        readableDatabase.rawQuery(
            "SELECT id, name, url, category, enabled, is_custom, last_fetched_at, last_error FROM feeds ORDER BY is_custom DESC, category ASC, name ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toFeedSource())
            }
        }
        return list
    }

    fun getEnabledFeeds(): List<FeedSource> = getAllFeeds().filter { it.enabled }

    fun setFeedEnabled(feedId: Long, enabled: Boolean) {
        val values = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        writableDatabase.update("feeds", values, "id = ?", arrayOf(feedId.toString()))
    }

    fun addCustomFeed(name: String, url: String, category: FeedCategory): Long {
        val values = ContentValues().apply {
            put("name", name.trim())
            put("url", url.trim())
            put("category", category.name)
            put("enabled", 1)
            put("is_custom", 1)
            put("last_fetched_at", 0L)
        }
        return writableDatabase.insertWithOnConflict("feeds", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun deleteCustomFeed(feedId: Long) {
        writableDatabase.delete("feeds", "id = ? AND is_custom = 1", arrayOf(feedId.toString()))
    }

    fun updateFeedFetchResult(feedId: Long, timestamp: Long, error: String?) {
        val values = ContentValues().apply {
            put("last_fetched_at", timestamp)
            if (error == null) putNull("last_error") else put("last_error", error.take(240))
        }
        writableDatabase.update("feeds", values, "id = ?", arrayOf(feedId.toString()))
    }

    // --- Articles ---

    fun upsertArticles(articles: List<Article>): Int {
        if (articles.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            for (article in articles) {
                val values = ContentValues().apply {
                    put("feed_id", article.feedId)
                    put("title", article.title)
                    put("summary", article.summary)
                    put("content", article.content)
                    put("url", article.url)
                    put("source_name", article.sourceName)
                    put("category", article.category.name)
                    put("published_at", article.publishedAt)
                    put("synced_at", article.syncedAt)
                    put("content_hash", article.contentHash)
                }
                val rowId = db.insertWithOnConflict("articles", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId != -1L) inserted++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return inserted
    }

    fun pruneExpiredArticles(retentionDays: Int): Int {
        val cutoff = System.currentTimeMillis() - retentionDays.toLong() * 24L * 60L * 60L * 1000L
        return writableDatabase.delete("articles", "synced_at < ?", arrayOf(cutoff.toString()))
    }

    fun getArticleCount(): Int {
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM articles", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getRecentArticles(limit: Int = 40, category: FeedCategory? = null): List<Article> {
        val list = mutableListOf<Article>()
        val sql = if (category != null) {
            "SELECT * FROM articles WHERE category = ? ORDER BY published_at DESC, synced_at DESC LIMIT ?"
        } else {
            "SELECT * FROM articles ORDER BY published_at DESC, synced_at DESC LIMIT ?"
        }
        val args = if (category != null) arrayOf(category.name, limit.toString()) else arrayOf(limit.toString())
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) list.add(c.toArticle())
        }
        return list
    }

    fun getArticleById(articleId: Long): Article? {
        return readableDatabase.rawQuery(
            "SELECT * FROM articles WHERE id = ? LIMIT 1",
            arrayOf(articleId.toString())
        ).use { c ->
            if (c.moveToFirst()) c.toArticle() else null
        }
    }

    fun searchArticlesFts(
        ftsQuery: String,
        category: FeedCategory? = null,
        limit: Int = 15
    ): List<Pair<Article, Double>> {
        val db = readableDatabase
        if (ftsQuery.isBlank()) return emptyList()
        if (hasFts5(db)) {
            return try {
                val results = mutableListOf<Pair<Article, Double>>()
                val sql = if (category != null) {
                    """
                    SELECT a.*, bm25(articles_fts, 4.0, 2.0, 1.0, 1.5, 1.0) AS rank_score
                    FROM articles_fts f
                    JOIN articles a ON a.id = f.rowid
                    WHERE articles_fts MATCH ? AND a.category = ?
                    ORDER BY rank_score ASC, a.published_at DESC
                    LIMIT ?
                    """.trimIndent()
                } else {
                    """
                    SELECT a.*, bm25(articles_fts, 4.0, 2.0, 1.0, 1.5, 1.0) AS rank_score
                    FROM articles_fts f
                    JOIN articles a ON a.id = f.rowid
                    WHERE articles_fts MATCH ?
                    ORDER BY rank_score ASC, a.published_at DESC
                    LIMIT ?
                    """.trimIndent()
                }
                val args = if (category != null) {
                    arrayOf(ftsQuery, category.name, limit.toString())
                } else {
                    arrayOf(ftsQuery, limit.toString())
                }
                db.rawQuery(sql, args).use { c ->
                    val rankCol = c.getColumnIndex("rank_score")
                    while (c.moveToNext()) {
                        val bm25 = if (rankCol >= 0) c.getDouble(rankCol) else 0.0
                        // SQLite bm25() returns negative scores (more negative = better match)
                        results.add(c.toArticle() to -bm25)
                    }
                }
                results
            } catch (_: Exception) {
                searchArticlesFallbackLike(ftsQuery, category, limit)
            }
        }
        return searchArticlesFallbackLike(ftsQuery, category, limit)
    }

    private fun searchArticlesFallbackLike(
        rawQuery: String,
        category: FeedCategory?,
        limit: Int
    ): List<Pair<Article, Double>> {
        val terms = rawQuery.replace("\"", "")
            .replace("*", "")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 && !it.equals("OR", true) && !it.equals("AND", true) }
            .take(5)
        if (terms.isEmpty()) return emptyList()

        val whereParts = terms.map { "(title LIKE ? OR summary LIKE ? OR content LIKE ?)" }
        val args = mutableListOf<String>()
        for (term in terms) {
            val pattern = "%$term%"
            args.add(pattern); args.add(pattern); args.add(pattern)
        }
        val categoryClause = if (category != null) {
            args.add(category.name)
            " AND category = ?"
        } else ""
        args.add(limit.toString())

        val sql = "SELECT * FROM articles WHERE (${whereParts.joinToString(" OR ")})$categoryClause ORDER BY published_at DESC LIMIT ?"
        val list = mutableListOf<Pair<Article, Double>>()
        readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val article = c.toArticle()
                val combined = "${article.title} ${article.summary} ${article.content}".lowercase()
                val hits = terms.count { combined.contains(it.lowercase()) }.toDouble()
                list.add(article to hits)
            }
        }
        return list.sortedByDescending { it.second }
    }

    fun clearAllArticles() {
        writableDatabase.delete("articles", null, null)
    }

    // --- Chat Messages ---

    fun getChatMessages(limit: Int = 100): List<ChatMessage> {
        val list = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT * FROM (SELECT * FROM chat_messages ORDER BY timestamp DESC, id DESC LIMIT ?) ORDER BY timestamp ASC, id ASC",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) list.add(c.toChatMessage())
        }
        return list
    }

    fun insertChatMessage(message: ChatMessage): Long {
        val values = ContentValues().apply {
            put("role", message.role.name)
            put("content", message.content)
            put("citations_json", encodeCitations(message.citations))
            put("engine_used", message.engineUsed)
            put("timestamp", message.timestamp)
            put("can_queue", if (message.canQueue) 1 else 0)
            put("queued_query", message.queuedQuery)
        }
        return writableDatabase.insert("chat_messages", null, values)
    }

    fun clearChatHistory() {
        writableDatabase.delete("chat_messages", null, null)
    }

    // --- Queued Queries ("Ask Now, Fetch Later") ---

    fun insertQueuedQuery(query: String): Long {
        val values = ContentValues().apply {
            put("query", query.trim())
            put("status", QueueStatus.PENDING.name)
            put("created_at", System.currentTimeMillis())
            put("completed_at", 0L)
            put("citations_json", "[]")
        }
        return writableDatabase.insert("queued_queries", null, values)
    }

    fun getAllQueuedQueries(): List<QueuedQuery> {
        val list = mutableListOf<QueuedQuery>()
        readableDatabase.rawQuery(
            "SELECT * FROM queued_queries ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) list.add(c.toQueuedQuery())
        }
        return list
    }

    fun getPendingQueuedQueries(): List<QueuedQuery> =
        getAllQueuedQueries().filter { it.status == QueueStatus.PENDING || it.status == QueueStatus.FAILED }

    fun updateQueuedQueryStatus(
        id: Long,
        status: QueueStatus,
        answer: String? = null,
        citations: List<Citation> = emptyList(),
        errorMessage: String? = null
    ) {
        val values = ContentValues().apply {
            put("status", status.name)
            if (status == QueueStatus.COMPLETED) {
                put("completed_at", System.currentTimeMillis())
            }
            if (answer != null) put("answer", answer)
            put("citations_json", encodeCitations(citations))
            if (errorMessage != null) put("error_message", errorMessage.take(300)) else putNull("error_message")
        }
        writableDatabase.update("queued_queries", values, "id = ?", arrayOf(id.toString()))
    }

    fun deleteQueuedQuery(id: Long) {
        writableDatabase.delete("queued_queries", "id = ?", arrayOf(id.toString()))
    }

    fun getDatabaseSizeBytes(): Long {
        val dbFile: File = appContext.getDatabasePath(DB_NAME)
        val walFile = File(dbFile.path + "-wal")
        return (if (dbFile.exists()) dbFile.length() else 0L) +
            (if (walFile.exists()) walFile.length() else 0L)
    }

    // --- Cursor Mappers & JSON helpers ---

    private fun Cursor.toFeedSource() = FeedSource(
        id = getLong(getColumnIndexOrThrow("id")),
        name = getString(getColumnIndexOrThrow("name")),
        url = getString(getColumnIndexOrThrow("url")),
        category = FeedCategory.fromString(getString(getColumnIndexOrThrow("category"))),
        enabled = getInt(getColumnIndexOrThrow("enabled")) == 1,
        isCustom = getInt(getColumnIndexOrThrow("is_custom")) == 1,
        lastFetchedAt = getLong(getColumnIndexOrThrow("last_fetched_at")),
        lastError = getString(getColumnIndexOrThrow("last_error"))
    )

    private fun Cursor.toArticle() = Article(
        id = getLong(getColumnIndexOrThrow("id")),
        feedId = getLong(getColumnIndexOrThrow("feed_id")),
        title = getString(getColumnIndexOrThrow("title")),
        summary = getString(getColumnIndexOrThrow("summary")),
        content = getString(getColumnIndexOrThrow("content")),
        url = getString(getColumnIndexOrThrow("url")),
        sourceName = getString(getColumnIndexOrThrow("source_name")),
        category = FeedCategory.fromString(getString(getColumnIndexOrThrow("category"))),
        publishedAt = getLong(getColumnIndexOrThrow("published_at")),
        syncedAt = getLong(getColumnIndexOrThrow("synced_at")),
        contentHash = getString(getColumnIndexOrThrow("content_hash"))
    )

    private fun Cursor.toChatMessage() = ChatMessage(
        id = getLong(getColumnIndexOrThrow("id")),
        role = if (getString(getColumnIndexOrThrow("role")) == MessageRole.USER.name) MessageRole.USER else MessageRole.ASSISTANT,
        content = getString(getColumnIndexOrThrow("content")),
        citations = decodeCitations(getString(getColumnIndexOrThrow("citations_json"))),
        engineUsed = getString(getColumnIndexOrThrow("engine_used")) ?: "",
        timestamp = getLong(getColumnIndexOrThrow("timestamp")),
        canQueue = getInt(getColumnIndexOrThrow("can_queue")) == 1,
        queuedQuery = getString(getColumnIndexOrThrow("queued_query"))
    )

    private fun Cursor.toQueuedQuery() = QueuedQuery(
        id = getLong(getColumnIndexOrThrow("id")),
        query = getString(getColumnIndexOrThrow("query")),
        status = runCatching { QueueStatus.valueOf(getString(getColumnIndexOrThrow("status"))) }
            .getOrDefault(QueueStatus.PENDING),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        completedAt = getLong(getColumnIndexOrThrow("completed_at")),
        answer = getString(getColumnIndexOrThrow("answer")),
        citations = decodeCitations(getString(getColumnIndexOrThrow("citations_json"))),
        errorMessage = getString(getColumnIndexOrThrow("error_message"))
    )

    companion object {
        private const val DB_NAME = "turnedoff_knowledge.db"
        private const val DB_VERSION = 1

        fun encodeCitations(citations: List<Citation>): String {
            val arr = JSONArray()
            for (c in citations) {
                arr.put(
                    JSONObject().apply {
                        put("index", c.index)
                        put("articleId", c.articleId)
                        put("title", c.title)
                        put("sourceName", c.sourceName)
                        put("publishedAt", c.publishedAt)
                        put("category", c.category)
                    }
                )
            }
            return arr.toString()
        }

        fun decodeCitations(json: String?): List<Citation> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                val out = mutableListOf<Citation>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    out.add(
                        Citation(
                            index = obj.optInt("index", i + 1),
                            articleId = obj.optLong("articleId", 0L),
                            title = obj.optString("title", ""),
                            sourceName = obj.optString("sourceName", ""),
                            publishedAt = obj.optLong("publishedAt", 0L),
                            category = obj.optString("category", "")
                        )
                    )
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
