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
        JarvisLog.d("TRANSCRIPT", "Dispatcher received raw=\"$rawInput\" normalized=\"$cleanedInput\" allowDevice=$allowDeviceControlRouting")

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

        // 1. Deterministic rule-based intent router ONLY — never let the LLM invent/decide device actions!
        val deviceCommand = if (allowDeviceControlRouting) {
            JarvisDeviceCommandExecutor.parseCommand(cleanedInput)
        } else null

        // 2. Device Control Mode: automatically switch JARVIS memory to Device Control
        if (deviceCommand != null) {
            JarvisLog.d("INTENT_CLASSIFIED", "mode=DEVICE_CONTROL command=$deviceCommand")
            JarvisStateBus.update { it.copy(activeMemoryMode = JarvisMemoryMode.DEVICE_CONTROL) }

            val cmdResult = try {
                JarvisLog.d("ACTION_CHOSEN", "Executing device command: $deviceCommand (permitted=${settings.jarvisDeviceControlEnabled})")
                if (deviceCommand is DeviceCommand.AppTask) {
                    appAutomationEngine.execute(
                        appQuery = deviceCommand.appQuery,
                        steps = deviceCommand.steps,
                        deviceControlPermitted = settings.jarvisDeviceControlEnabled,
                        activeModelPath = settings.activeModelPath
                    )
                } else {
                    val primaryResult = deviceCommandExecutor.execute(
                        command = deviceCommand,
                        deviceControlPermitted = settings.jarvisDeviceControlEnabled
                    )
                    when {
                        // Post-launch Play/Search completion when launching YouTube, RVX Music, YouTube Music, or deep links
                        deviceCommand is DeviceCommand.PlayMusic &&
                            primaryResult.executed &&
                            primaryResult.needsPostLaunchPlayAutomation &&
                            !primaryResult.launchedPackage.isNullOrBlank() &&
                            settings.jarvisDeviceControlEnabled -> {
                            if (JarvisAccessibilityService.getActiveInstance() != null) {
                                JarvisLog.d(
                                    "ACTION_CHOSEN",
                                    "Running post-launch Play automation in ${primaryResult.launchedPackage} (openedViaSearch=${primaryResult.openedViaSearchIntent})"
                                )
                                appAutomationEngine.completeMediaPlayback(
                                    targetPackage = primaryResult.launchedPackage,
                                    appLabel = primaryResult.launchedAppLabel ?: deviceCommand.appHint ?: "Music",
                                    song = deviceCommand.song,
                                    artist = deviceCommand.artist,
                                    openedViaSearchIntent = primaryResult.openedViaSearchIntent
                                )
                            } else {
                                val songLabel = if (!deviceCommand.artist.isNullOrBlank()) {
                                    "\"${deviceCommand.song}\" by ${deviceCommand.artist}"
                                } else "\"${deviceCommand.song}\""
                                val appName = primaryResult.launchedAppLabel ?: deviceCommand.appHint ?: "the app"
                                val guideMsg = "Opened $appName for $songLabel. Enable \"JARVIS App Controller\" in the JARVIS tab so JARVIS can automatically press Play."
                                primaryResult.copy(displayMessage = guideMsg, spokenMessage = guideMsg)
                            }
                        }

                        // Last-resort Accessibility fallback if ALL PlayMusic media intents & deep links failed
                        deviceCommand is DeviceCommand.PlayMusic &&
                            !primaryResult.executed &&
                            settings.jarvisDeviceControlEnabled &&
                            JarvisAccessibilityService.getActiveInstance() != null -> {
                            val query = if (!deviceCommand.artist.isNullOrBlank()) {
                                "${deviceCommand.song} ${deviceCommand.artist}"
                            } else deviceCommand.song
                            JarvisLog.w("ACTION_CHOSEN", "PlayMusic media intents unresolved; trying last-resort Accessibility fallback for \"$query\"")
                            val resolved = deviceCommand.appHint?.let { deviceCommandExecutor.resolveInstalledApp(it) }
                            if (resolved != null && deviceCommandExecutor.launchAppPackage(resolved.first)) {
                                appAutomationEngine.completeMediaPlayback(
                                    targetPackage = resolved.first,
                                    appLabel = resolved.second,
                                    song = deviceCommand.song,
                                    artist = deviceCommand.artist,
                                    openedViaSearchIntent = false
                                )
                            } else {
                                appAutomationEngine.execute(
                                    appQuery = deviceCommand.appHint ?: "music",
                                    steps = listOf(AppStep.SearchAndOpen(query)),
                                    deviceControlPermitted = true,
                                    activeModelPath = settings.activeModelPath
                                )
                            }
                        }

                        // For "play music" / "resume music": also tap any visible on-screen Play button if Accessibility is enabled
                        deviceCommand is DeviceCommand.MediaControl &&
                            deviceCommand.action == MediaAction.PLAY &&
                            settings.jarvisDeviceControlEnabled &&
                            JarvisAccessibilityService.getActiveInstance() != null -> {
                            appAutomationEngine.tapVisiblePlayButtonIfNeeded() ?: primaryResult
                        }

                        else -> primaryResult
                    }
                }
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                val errMsg = "I heard \"$cleanedInput\" but couldn't run that command because $reason."
                JarvisLog.e("ACTION_RESULT", errMsg, t)
                DeviceCommandResult(executed = false, displayMessage = errMsg, spokenMessage = errMsg)
            }

            JarvisLog.d("ACTION_RESULT", "executed=${cmdResult.executed} msg=\"${cmdResult.displayMessage}\"")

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

        // 3. Q&A / Conversation Mode: no device rule matched -> fall back to Q&A (zero ACTION: tags)
        JarvisLog.d("INTENT_CLASSIFIED", "mode=QA_CONVERSATION (no deterministic device rule matched)")
        JarvisStateBus.update { it.copy(activeMemoryMode = JarvisMemoryMode.QA_CONVERSATION) }

        var learnedOnline = false
        val response = withContext(Dispatchers.IO) {
            val deterministic = LocalDeterministicSolver.trySolve(cleanedInput)
            if (deterministic != null) {
                JarvisLog.d("ACTION_CHOSEN", "Deterministic Q&A solver matched: ${deterministic.engineLabel}")
            } else {
                JarvisLog.d("ACTION_CHOSEN", "RAG + Local LLM Q&A (model=${settings.activeModelName ?: "Instant RAG"})")
            }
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
            .ifBlank { "I couldn't generate an answer for \"$cleanedInput\"." }
        JarvisLog.d("ACTION_RESULT", "Q&A engine=${response.engineUsed} answerLen=${cleanAnswer.length}")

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
