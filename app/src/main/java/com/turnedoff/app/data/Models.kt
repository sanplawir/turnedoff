package com.turnedoff.app.data

enum class FeedCategory(val displayName: String) {
    WORLD("World"),
    TECH("Tech"),
    SCIENCE("Science"),
    BUSINESS("Business"),
    SPORTS("Sports"),
    CUSTOM("Custom");

    companion object {
        fun fromString(value: String): FeedCategory =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) || it.displayName.equals(value, ignoreCase = true) }
                ?: CUSTOM
    }
}

data class FeedSource(
    val id: Long = 0L,
    val name: String,
    val url: String,
    val category: FeedCategory,
    val enabled: Boolean = true,
    val isCustom: Boolean = false,
    val lastFetchedAt: Long = 0L,
    val lastError: String? = null
)

data class Article(
    val id: Long = 0L,
    val feedId: Long,
    val title: String,
    val summary: String,
    val content: String,
    val url: String,
    val sourceName: String,
    val category: FeedCategory,
    val publishedAt: Long,
    val syncedAt: Long,
    val contentHash: String
)

data class Citation(
    val index: Int,
    val articleId: Long,
    val title: String,
    val sourceName: String,
    val publishedAt: Long,
    val category: String
)

enum class MessageRole { USER, ASSISTANT }

data class ChatMessage(
    val id: Long = 0L,
    val role: MessageRole,
    val content: String,
    val citations: List<Citation> = emptyList(),
    val engineUsed: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val canQueue: Boolean = false,
    val queuedQuery: String? = null
)

enum class QueueStatus { PENDING, FETCHING, COMPLETED, FAILED }

data class QueuedQuery(
    val id: Long = 0L,
    val query: String,
    val status: QueueStatus = QueueStatus.PENDING,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long = 0L,
    val answer: String? = null,
    val citations: List<Citation> = emptyList(),
    val errorMessage: String? = null
)

data class AppSettings(
    val wifiOnlySync: Boolean = false,
    val autoSyncIntervalHours: Int = 6,
    val retentionDays: Int = 14,
    val lastSyncTimestamp: Long = 0L,
    val activeModelPath: String? = null,
    val activeModelName: String? = null,
    val userChoseInstantRag: Boolean = false,
    val maxTokens: Int = 1024,
    val jarvisBackgroundEnabled: Boolean = false,
    val jarvisAutoSpeak: Boolean = true,
    val jarvisDeviceControlEnabled: Boolean = false,
    val jarvisPreferNeuralVoice: Boolean = false,
    val voiceprintEnabled: Boolean = false,
    val voiceprintSensitivity: String = "BALANCED"
)

data class SyncStats(
    val feedsAttempted: Int = 0,
    val feedsSucceeded: Int = 0,
    val newArticlesSaved: Int = 0,
    val expiredArticlesRemoved: Int = 0,
    val queuedAnswered: Int = 0,
    val syncedAt: Long = System.currentTimeMillis(),
    val errorSummary: String? = null
)

data class InstalledModel(
    val name: String,
    val filePath: String,
    val sizeBytes: Long,
    val addedAt: Long,
    val isManaged: Boolean = true,
    val sourceLabel: String = "App Storage",
    val contentUri: String? = null
)

data class ModelCatalogItem(
    val id: String,
    val name: String,
    val tier: String,
    val sizeLabel: String,
    val ramRequired: String,
    val description: String,
    val downloadUrl: String,
    val fileName: String
)

data class NetworkStatus(
    val isOnline: Boolean = false,
    val isWifi: Boolean = false
)
