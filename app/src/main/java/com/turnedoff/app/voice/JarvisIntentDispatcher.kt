package com.turnedoff.app.voice

import com.turnedoff.app.ai.LocalDeterministicSolver
import com.turnedoff.app.ai.LocalRagSearchEngine
import com.turnedoff.app.ai.OnDeviceLlmEngine
import com.turnedoff.app.ai.QueryIntent
import com.turnedoff.app.data.AppPreferences
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.Citation
import com.turnedoff.app.data.MessageRole
import com.turnedoff.app.data.TurnedOffDatabase
import com.turnedoff.app.sync.BroadKnowledgeFetcher
import com.turnedoff.app.sync.ConnectivityObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class JarvisDispatchOutcome(
    val displayAnswer: String,
    val spokenText: String,
    val citations: List<Citation>,
    val engineUsed: String,
    val isDeviceCommand: Boolean,
    val learnedNewOnline: Boolean,
    val canQueue: Boolean,
    val commandExecuted: Boolean = false
)

/**
 * Unified Dual-Mode Intent Router for JARVIS (used by both the floating popup & the Ask screen):
 * - Questions / Conversation -> switches [JarvisMemoryMode.QA_CONVERSATION] and answers directly
 *   with ZERO ACTION: tag injection.
 * - Instructions / Commands -> automatically switches [JarvisMemoryMode.DEVICE_CONTROL] and routes
 *   to [JarvisDeviceCommandExecutor] or cross-app [AppAutomationEngine].
 */
class JarvisIntentDispatcher(
    private val preferences: AppPreferences,
    private val database: TurnedOffDatabase,
    private val ragEngine: LocalRagSearchEngine,
    private val llmEngine: OnDeviceLlmEngine,
    private val broadKnowledgeFetcher: BroadKnowledgeFetcher,
    private val connectivityObserver: ConnectivityObserver,
    private val deviceCommandExecutor: JarvisDeviceCommandExecutor,
    private val appAutomationEngine: AppAutomationEngine
) {

    suspend fun dispatch(
        rawInput: String,
        allowDeviceControlRouting: Boolean,
        onUserMessagePersisted: (suspend () -> Unit)? = null
    ): JarvisDispatchOutcome {
        val cleanedInput = SpokenTextNormalizer.normalize(rawInput).ifBlank { rawInput.trim() }
        val settings = preferences.settings.value

        val priorHistory = withContext(Dispatchers.IO) {
            database.getChatMessages(limit = 20).takeLast(6)
        }

        withContext(Dispatchers.IO) {
            database.insertChatMessage(
                ChatMessage(
                    role = MessageRole.USER,
                    content = cleanedInput,
                    timestamp = System.currentTimeMillis()
                )
            )
        }
        onUserMessagePersisted?.invoke()

        // 1. Classify whether this input is an instruction/command or a conversational question
        var deviceCommand = if (allowDeviceControlRouting) {
            JarvisDeviceCommandExecutor.parseCommand(cleanedInput)
        } else null

        if (deviceCommand == null && allowDeviceControlRouting && settings.jarvisDeviceControlEnabled) {
            deviceCommand = withContext(Dispatchers.IO) {
                llmEngine.classifyDeviceCommand(cleanedInput, settings.activeModelPath)
            }
        }

        // 2. Device Control Mode: automatically switch JARVIS memory to Device Control
        if (deviceCommand != null) {
            JarvisStateBus.update { it.copy(activeMemoryMode = JarvisMemoryMode.DEVICE_CONTROL) }

            val cmdResult = if (deviceCommand is DeviceCommand.AppTask) {
                appAutomationEngine.execute(
                    appQuery = deviceCommand.appQuery,
                    steps = deviceCommand.steps,
                    deviceControlPermitted = settings.jarvisDeviceControlEnabled,
                    activeModelPath = settings.activeModelPath
                )
            } else {
                deviceCommandExecutor.execute(
                    command = deviceCommand,
                    deviceControlPermitted = settings.jarvisDeviceControlEnabled
                )
            }

            val engineLabel = when {
                !settings.jarvisDeviceControlEnabled -> "JARVIS · Permission Required"
                deviceCommand is DeviceCommand.AppTask && cmdResult.executed -> "JARVIS · App Control"
                cmdResult.executed -> "JARVIS · Device Control"
                else -> "JARVIS · Device Control"
            }

            withContext(Dispatchers.IO) {
                database.insertChatMessage(
                    ChatMessage(
                        role = MessageRole.ASSISTANT,
                        content = cmdResult.displayMessage,
                        engineUsed = engineLabel,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }

            return JarvisDispatchOutcome(
                displayAnswer = cmdResult.displayMessage,
                spokenText = cmdResult.spokenMessage,
                citations = emptyList(),
                engineUsed = engineLabel,
                isDeviceCommand = true,
                learnedNewOnline = false,
                canQueue = false,
                commandExecuted = cmdResult.executed
            )
        }

        // 3. Q&A / Conversation Mode: switch JARVIS memory cleanly to Q&A (zero ACTION: tags)
        JarvisStateBus.update { it.copy(activeMemoryMode = JarvisMemoryMode.QA_CONVERSATION) }

        var learnedOnline = false
        val response = withContext(Dispatchers.IO) {
            val deterministic = LocalDeterministicSolver.trySolve(cleanedInput)
            var retrieval = ragEngine.retrieve(cleanedInput, limit = 5)
            val isOnline = connectivityObserver.status.value.isOnline

            if (deterministic == null && isOnline &&
                (!retrieval.hasStrongMatch || retrieval.intent == QueryIntent.NEWS_BRIEFING)
            ) {
                val fetched = withTimeoutOrNull(4200L) {
                    broadKnowledgeFetcher.fetchBroadKnowledge(
                        query = cleanedInput,
                        intent = retrieval.intent,
                        includeNews = retrieval.intent == QueryIntent.NEWS_BRIEFING
                    )
                }.orEmpty()
                if (fetched.isNotEmpty()) {
                    database.upsertArticles(fetched)
                    learnedOnline = true
                    retrieval = ragEngine.retrieve(cleanedInput, limit = 5)
                }
            }

            val latestSettings = preferences.settings.value
            llmEngine.answerWithRag(
                userQuery = cleanedInput,
                retrieval = retrieval,
                totalCachedArticles = database.getArticleCount(),
                lastSyncTimestamp = latestSettings.lastSyncTimestamp,
                activeModelPath = latestSettings.activeModelPath,
                activeModelName = latestSettings.activeModelName,
                maxTokens = latestSettings.maxTokens,
                isOnline = isOnline,
                justLearnedOnline = learnedOnline,
                recentHistory = priorHistory,
                allowDeviceActionTags = false
            )
        }

        val cleanAnswer = JarvisDeviceCommandExecutor.stripActionTags(response.answer)
            .ifBlank { "I heard your question, but couldn't generate a clear answer right now. Please try asking again." }

        val cleanSpoken = JarvisDeviceCommandExecutor.stripActionTags(
            response.spokenSummary.ifBlank { OnDeviceLlmEngine.cleanForSpeech(cleanAnswer) }
        ).ifBlank { OnDeviceLlmEngine.cleanForSpeech(cleanAnswer) }

        withContext(Dispatchers.IO) {
            database.insertChatMessage(
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = cleanAnswer,
                    citations = response.citations,
                    engineUsed = response.engineUsed,
                    timestamp = System.currentTimeMillis(),
                    canQueue = response.canQueue,
                    queuedQuery = if (response.canQueue) cleanedInput else null
                )
            )
        }

        return JarvisDispatchOutcome(
            displayAnswer = cleanAnswer,
            spokenText = cleanSpoken,
            citations = response.citations,
            engineUsed = response.engineUsed,
            isDeviceCommand = false,
            learnedNewOnline = learnedOnline,
            canQueue = response.canQueue,
            commandExecuted = false
        )
    }
}
