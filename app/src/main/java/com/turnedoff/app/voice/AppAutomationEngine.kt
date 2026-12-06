package com.turnedoff.app.voice

import android.content.Context
import com.turnedoff.app.ai.OnDeviceLlmEngine
import kotlinx.coroutines.delay

sealed class AppStep {
    data class SearchAndOpen(val query: String) : AppStep()
    data class SearchInApp(val query: String) : AppStep()
    data class FindAndTap(val target: String) : AppStep()
    data class TypeText(val text: String, val fieldHint: String? = null) : AppStep()
    data class CreateNote(val content: String) : AppStep()
    data class Scroll(val forward: Boolean) : AppStep()
    data object GoBack : AppStep()
}

/**
 * Executes cross-app UI automation tasks securely on top of [JarvisAccessibilityService]
 * and [AppUiMemoryStore].
 *
 * Security Guarantees:
 * - Requires [deviceControlPermitted] == true AND explicit Android Accessibility opt-in.
 * - Blocks sensitive packages (installers, permissions, banking/wallets, password managers).
 * - Never enters text into password fields or taps destructive/payment/permission buttons.
 * - Enforces a strict step ceiling and timeout per command.
 */
class AppAutomationEngine(
    private val context: Context,
    private val deviceExecutor: JarvisDeviceCommandExecutor,
    private val uiMemoryStore: AppUiMemoryStore,
    private val llmEngine: OnDeviceLlmEngine
) {

    suspend fun execute(
        appQuery: String?,
        steps: List<AppStep>,
        deviceControlPermitted: Boolean,
        activeModelPath: String?
    ): DeviceCommandResult {
        if (!deviceControlPermitted) {
            val msg = "Device Control is turned off. Enable \"Allow JARVIS Device Control\" in the JARVIS tab to control apps."
            return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }

        val service = JarvisAccessibilityService.getActiveInstance()
        val hasAccessibility = service != null && JarvisAccessibilityService.isEnabled(context)

        var targetPackage: String? = null
        var targetAppLabel = appQuery?.trim().orEmpty()

        if (!appQuery.isNullOrBlank()) {
            val resolved = deviceExecutor.resolveInstalledApp(appQuery)
            if (resolved == null) {
                val msg = "I couldn't find an installed app named \"$appQuery\" on your device."
                return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
            }
            targetPackage = resolved.first
            targetAppLabel = resolved.second

            if (AppSecurityPolicy.isBlockedSensitivePackage(targetPackage)) {
                val msg = "For your security, JARVIS won't automate inside $targetAppLabel."
                return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
            }

            val launched = deviceExecutor.launchAppPackage(targetPackage)
            if (!launched) {
                val msg = "Unable to open $targetAppLabel on this device."
                return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
            }

            if (!hasAccessibility) {
                val msg = "Opened $targetAppLabel. To search and tap inside apps automatically, enable \"JARVIS App Controller\" in Android Accessibility Settings (open the JARVIS tab to grant it)."
                return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
            }
        } else if (!hasAccessibility) {
            val msg = "Enable \"JARVIS App Controller\" in Android Accessibility Settings (open the JARVIS tab) so JARVIS can control the app on your screen."
            return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }

        val activeService = service!!
        var screen: JarvisAccessibilityService.CapturedScreen = waitForAppScreen(activeService, targetPackage)
            ?: run {
                val msg = if (targetAppLabel.isNotBlank()) {
                    "Opened $targetAppLabel, but couldn't read its screen layout yet."
                } else {
                    "Couldn't read the active app screen. Make sure an app is open and try again."
                }
                return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
            }

        val activePkg = screen.packageName
        if (AppSecurityPolicy.isBlockedSensitivePackage(activePkg)) {
            val msg = "Stopped for your security: JARVIS does not automate sensitive system, password, or payment screens."
            return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }

        if (targetAppLabel.isBlank()) {
            targetAppLabel = deviceExecutor.resolveAppLabel(activePkg) ?: activePkg.substringAfterLast('.')
        }

        // Automatically learn this app's UI controls from the live view hierarchy
        uiMemoryStore.learnFromUiTree(activePkg, targetAppLabel, screen.snapshots)

        val outcomes = mutableListOf<String>()
        for (step in steps.take(MAX_STEPS_PER_COMMAND)) {
            val stepOutcome = executeSingleStep(
                service = activeService,
                initialScreen = screen,
                appPackage = activePkg,
                appLabel = targetAppLabel,
                step = step,
                activeModelPath = activeModelPath
            )
            if (!stepOutcome.success) {
                return DeviceCommandResult(
                    executed = false,
                    displayMessage = stepOutcome.message,
                    spokenMessage = stepOutcome.message
                )
            }
            outcomes += stepOutcome.message
            delay(450L)
            screen = activeService.captureActiveAppScreen(activePkg) ?: screen
            uiMemoryStore.learnFromUiTree(screen.packageName, targetAppLabel, screen.snapshots)
        }

        val finalMsg = outcomes.lastOrNull() ?: "Done in $targetAppLabel."
        return DeviceCommandResult(
            executed = true,
            displayMessage = finalMsg,
            spokenMessage = finalMsg
        )
    }

    /**
     * Completes media playback AFTER an app was launched for a PlayMusic command.
     * Handles all real-world app landing states:
     * 1. Already playing (Pause button visible) -> confirms playback.
     * 2. Landed on Search Results (e.g., YouTube, Spotify deep link) -> taps matching song/video & Play.
     * 3. Landed on Home screen (e.g., RVX Music / YouTube Music cold start ignoring MEDIA_PLAY_FROM_SEARCH)
     *    -> taps Search icon, enters clean query, submits/taps suggestion, taps top result & Play!
     */
    suspend fun completeMediaPlayback(
        targetPackage: String,
        appLabel: String,
        song: String,
        artist: String?,
        openedViaSearchIntent: Boolean
    ): DeviceCommandResult {
        val label = if (!artist.isNullOrBlank()) "\"$song\" by $artist" else "\"$song\""
        val searchQuery = if (!artist.isNullOrBlank()) "$song $artist" else song
        val service = JarvisAccessibilityService.getActiveInstance()
        if (service == null || !JarvisAccessibilityService.isEnabled(context)) {
            val msg = "Opened $appLabel for $label. Enable \"JARVIS App Controller\" in the JARVIS tab so JARVIS can automatically tap Play."
            return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        }
        if (AppSecurityPolicy.isBlockedSensitivePackage(targetPackage)) {
            val msg = "For your security, JARVIS won't automate inside $appLabel."
            return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }

        JarvisLog.d("APP_AUTO", "completeMediaPlayback pkg=$targetPackage label=$appLabel query=\"$searchQuery\" openedViaSearch=$openedViaSearchIntent")
        var screen = waitForInteractiveAppScreen(service, targetPackage)
        if (screen == null) {
            val msg = "Opened $appLabel, but couldn't read its screen layout yet to press Play."
            JarvisLog.w("APP_AUTO", msg)
            return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        }
        uiMemoryStore.learnFromUiTree(screen.packageName, appLabel, screen.snapshots)

        // 1. Check if playback already started automatically!
        if (UiTreeNavigator.isMediaAlreadyPlaying(screen.snapshots)) {
            val msg = "Playing $label in $appLabel."
            JarvisLog.d("APP_AUTO", "Playback already active in $appLabel (Pause control visible)")
            return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        }

        val profile = uiMemoryStore.getProfile(screen.packageName)

        // 2. Determine whether the app actually landed on Search Results vs its Home tab
        val landedOnSearchResults = openedViaSearchIntent && hasVisibleMediaSearchContext(screen.snapshots, song, artist, searchQuery)
        JarvisLog.d("APP_AUTO", "completeMediaPlayback landedOnSearchResults=$landedOnSearchResults nodes=${screen.snapshots.size}")

        if (!landedOnSearchResults) {
            // App landed on Home (e.g., RVX Music cold start) or direct launch -> run in-app Search first!
            val searched = performInAppSearch(service, screen, screen.packageName, searchQuery, profile)
            if (searched != null) {
                screen = searched
                // Give media search results a moment to populate from network
                delay(750L)
                screen = service.captureActiveAppScreen(targetPackage) ?: screen
            } else {
                JarvisLog.w("APP_AUTO", "Couldn't find search bar in $appLabel; checking for direct Play button")
                val playBtn = UiTreeNavigator.findMediaPlayButton(screen.snapshots)
                if (playBtn != null && service.clickSnapshot(screen, playBtn)) {
                    val msg = "Playing $label in $appLabel."
                    return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
                }
                val msg = "Opened $appLabel, but couldn't find its Search or Play button for $label."
                return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
            }
        }

        // 3. On Search Results screen: pick best matching song/video result (or explicit Play button) and tap it!
        val resultNode = UiTreeNavigator.findBestMediaResultNode(
            nodes = screen.snapshots,
            song = song,
            artist = artist,
            rawSearchQuery = searchQuery
        )
        if (resultNode != null) {
            JarvisLog.d("APP_AUTO", "Tapping media result label=\"${resultNode.label}\" y=${resultNode.boundsTop} in $appLabel")
            val tappedResult = service.clickSnapshot(screen, resultNode)
            if (tappedResult) {
                delay(1150L)
                val afterScreen = service.captureActiveAppScreen(targetPackage)
                if (afterScreen != null) {
                    if (UiTreeNavigator.isMediaAlreadyPlaying(afterScreen.snapshots)) {
                        val msg = "Playing $label in $appLabel."
                        JarvisLog.d("APP_AUTO", "Confirmed active playback after tapping result in $appLabel")
                        return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
                    }
                    // If tapping the result opened a song/album detail view with a Play button, tap Play!
                    val playBtn = UiTreeNavigator.findMediaPlayButton(afterScreen.snapshots)
                    if (playBtn != null) {
                        JarvisLog.d("APP_AUTO", "Found Play button after opening result (\"${playBtn.label}\"); tapping Play")
                        service.clickSnapshot(afterScreen, playBtn)
                    }
                }
                val msg = "Playing $label in $appLabel."
                return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
            }
        }

        // 4. Fallback: tap any explicit Play button visible on screen
        val directPlayBtn = UiTreeNavigator.findMediaPlayButton(screen.snapshots)
        if (directPlayBtn != null && service.clickSnapshot(screen, directPlayBtn)) {
            val msg = "Playing $label in $appLabel."
            JarvisLog.d("APP_AUTO", "Tapped direct Play button \"${directPlayBtn.label}\" in $appLabel")
            return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        }

        val msg = "Searched $appLabel for $label, but couldn't find a playable track or Play button to tap."
        JarvisLog.w("APP_AUTO", msg)
        return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
    }

    /**
     * For standalone "play" / "resume music" voice commands: if Accessibility is active and a safe
     * on-screen Play button is visible (and media isn't already playing), taps it directly.
     */
    suspend fun tapVisiblePlayButtonIfNeeded(): DeviceCommandResult? {
        val service = JarvisAccessibilityService.getActiveInstance() ?: return null
        if (!JarvisAccessibilityService.isEnabled(context)) return null
        val screen = service.captureActiveAppScreen(null) ?: return null
        if (AppSecurityPolicy.isBlockedSensitivePackage(screen.packageName)) return null
        if (UiTreeNavigator.isMediaAlreadyPlaying(screen.snapshots)) return null
        val playBtn = UiTreeNavigator.findMediaPlayButton(screen.snapshots) ?: return null
        val clicked = service.clickSnapshot(screen, playBtn)
        return if (clicked) {
            val appName = deviceExecutor.resolveAppLabel(screen.packageName) ?: "current app"
            val msg = "Pressed Play in $appName."
            JarvisLog.d("APP_AUTO", msg)
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else null
    }

    private fun hasVisibleMediaSearchContext(
        nodes: List<UiNodeSnapshot>,
        song: String,
        artist: String?,
        searchQuery: String
    ): Boolean {
        val songLower = song.trim().lowercase()
        val artistLower = artist?.trim()?.lowercase().orEmpty()
        val queryLower = searchQuery.trim().lowercase()

        // Check if a top search bar displays our query (e.g., YouTube search results header)
        val hasQueryInHeader = nodes.any { node ->
            node.boundsTop in 0..260 &&
                (node.text.lowercase().contains(songLower) ||
                    (artistLower.isNotBlank() && node.text.lowercase().contains(artistLower)) ||
                    node.text.lowercase().contains(queryLower))
        }
        if (hasQueryInHeader) return true

        // Or check if a matching song/artist card is already visible in the content area
        val hasMatchingCard = nodes.any { node ->
            !node.isEditable &&
                node.isEffectivelyClickable &&
                node.boundsTop >= 220 &&
                (node.text.lowercase().contains(songLower) || node.contentDescription.lowercase().contains(songLower)) &&
                (artistLower.isBlank() ||
                    node.text.lowercase().contains(artistLower) ||
                    node.contentDescription.lowercase().contains(artistLower))
        }
        return hasMatchingCard
    }

    private suspend fun waitForInteractiveAppScreen(
        service: JarvisAccessibilityService,
        expectedPackage: String
    ): JarvisAccessibilityService.CapturedScreen? {
        var bestSeen: JarvisAccessibilityService.CapturedScreen? = null
        // Wait up to ~5.5s for cold-starting apps (like RVX Music / YouTube) to clear splash screen
        repeat(22) { attempt ->
            val screen = service.captureActiveAppScreen(expectedPackage)
            if (screen != null && screen.packageName.equals(expectedPackage, ignoreCase = true)) {
                if (bestSeen == null || screen.snapshots.size > bestSeen!!.snapshots.size) {
                    bestSeen = screen
                }
                val meaningfulNodes = screen.snapshots.count {
                    it.isEffectivelyClickable || it.isEditable || it.label.isNotBlank()
                }
                if (meaningfulNodes >= 4 && attempt >= 2) {
                    return screen
                }
            }
            delay(250L)
        }
        return bestSeen ?: service.captureActiveAppScreen(expectedPackage)
    }

    private data class StepOutcome(val success: Boolean, val message: String)

    private suspend fun executeSingleStep(
        service: JarvisAccessibilityService,
        initialScreen: JarvisAccessibilityService.CapturedScreen,
        appPackage: String,
        appLabel: String,
        step: AppStep,
        activeModelPath: String?
    ): StepOutcome {
        var screen = initialScreen
        val profile = uiMemoryStore.getProfile(appPackage)

        return when (step) {
            is AppStep.SearchAndOpen -> {
                val alreadyVisible = findTargetAcrossScrolls(
                    service = service,
                    startScreen = screen,
                    target = step.query,
                    maxScrolls = 0
                )
                if (alreadyVisible != null && isStrongDirectMatch(alreadyVisible.second.label, step.query, appLabel)) {
                    if (AppSecurityPolicy.isDangerousActionTarget(alreadyVisible.second)) {
                        return StepOutcome(false, securityRefusalMessage(alreadyVisible.second.label))
                    }
                    val clicked = service.clickSnapshot(alreadyVisible.first, alreadyVisible.second)
                    return if (clicked) {
                        StepOutcome(true, "Opened \"${alreadyVisible.second.label.ifBlank { step.query }}\" in $appLabel.")
                    } else {
                        StepOutcome(false, "Found \"${step.query}\" in $appLabel, but couldn't tap it.")
                    }
                }

                // Trigger in-app search first
                val searchedScreen = performInAppSearch(service, screen, appPackage, step.query, profile)
                    ?: return StepOutcome(false, "Couldn't find a search bar inside $appLabel.")
                screen = searchedScreen

                val found = findTargetAcrossScrolls(
                    service = service,
                    startScreen = screen,
                    target = step.query,
                    maxScrolls = 3
                )
                if (found == null) {
                    return StepOutcome(false, "Searched \"$appLabel\" for \"${step.query}\", but didn't see a matching item to open.")
                }
                if (AppSecurityPolicy.isDangerousActionTarget(found.second)) {
                    return StepOutcome(false, securityRefusalMessage(found.second.label))
                }
                val clicked = service.clickSnapshot(found.first, found.second)
                if (clicked) {
                    StepOutcome(true, "Found and opened \"${found.second.label.ifBlank { step.query }}\" in $appLabel.")
                } else {
                    StepOutcome(false, "Found \"${step.query}\" in $appLabel, but couldn't tap it.")
                }
            }

            is AppStep.SearchInApp -> {
                val searchedScreen = performInAppSearch(service, screen, appPackage, step.query, profile)
                    ?: return StepOutcome(false, "Couldn't find a search bar inside $appLabel.")
                uiMemoryStore.learnFromUiTree(searchedScreen.packageName, appLabel, searchedScreen.snapshots)
                StepOutcome(true, "Searched \"${step.query}\" in $appLabel.")
            }

            is AppStep.FindAndTap -> {
                val found = findTargetAcrossScrolls(
                    service = service,
                    startScreen = screen,
                    target = step.target,
                    maxScrolls = 3,
                    profile = profile
                )
                val targetPair = found ?: run {
                    // Fallback to isolated on-device LLM UI selector when deterministic match is unsure
                    val (menu, idxMap) = UiTreeNavigator.formatCompactScreenMenuForLlm(screen.snapshots)
                    val pickedIdx = llmEngine.pickUiElementIndex(
                        goal = step.target,
                        numberedScreenMenu = menu,
                        validIndices = idxMap.keys,
                        activeModelPath = activeModelPath
                    )
                    pickedIdx?.let { idx -> idxMap[idx]?.let { screen to it } }
                }

                if (targetPair == null) {
                    return StepOutcome(false, "Couldn't find \"${step.target}\" on screen in $appLabel.")
                }
                if (AppSecurityPolicy.isDangerousActionTarget(targetPair.second)) {
                    return StepOutcome(false, securityRefusalMessage(targetPair.second.label))
                }
                val clicked = service.clickSnapshot(targetPair.first, targetPair.second)
                if (clicked) {
                    StepOutcome(true, "Tapped \"${targetPair.second.label.ifBlank { step.target }}\" in $appLabel.")
                } else {
                    StepOutcome(false, "Found \"${step.target}\" in $appLabel, but couldn't tap it.")
                }
            }

            is AppStep.CreateNote -> {
                var current = screen
                var input = UiTreeNavigator.findEditableInput(current.snapshots, fieldHint = null)
                if (input == null) {
                    val createBtn = findCreateButton(current.snapshots, profile)
                    if (createBtn != null && !AppSecurityPolicy.isDangerousActionTarget(createBtn)) {
                        service.clickSnapshot(current, createBtn)
                        delay(700L)
                        current = service.captureActiveAppScreen(appPackage) ?: current
                        uiMemoryStore.learnFromUiTree(current.packageName, appLabel, current.snapshots)
                        input = UiTreeNavigator.findEditableInput(current.snapshots, fieldHint = null)
                    }
                }
                if (input == null) {
                    return StepOutcome(false, "Couldn't find a text field to write in $appLabel.")
                }
                val ok = service.setTextOnSnapshot(current, input, step.content, submitIme = false)
                if (ok) {
                    StepOutcome(true, "Wrote \"${step.content}\" in $appLabel.")
                } else {
                    StepOutcome(false, "Couldn't enter text in $appLabel.")
                }
            }

            is AppStep.TypeText -> {
                val input = UiTreeNavigator.findEditableInput(screen.snapshots, step.fieldHint)
                    ?: return StepOutcome(false, "Couldn't find a safe text box to type into in $appLabel.")
                val ok = service.setTextOnSnapshot(screen, input, step.text, submitIme = false)
                if (ok) {
                    StepOutcome(true, "Typed \"${step.text}\" in $appLabel.")
                } else {
                    StepOutcome(false, "Unable to type into $appLabel.")
                }
            }

            is AppStep.Scroll -> {
                val scrollable = UiTreeNavigator.findScrollableNode(screen.snapshots)
                    ?: return StepOutcome(false, "Nothing scrollable is visible in $appLabel.")
                val ok = service.scrollSnapshot(screen, scrollable, step.forward)
                if (ok) {
                    StepOutcome(true, if (step.forward) "Scrolled down in $appLabel." else "Scrolled up in $appLabel.")
                } else {
                    StepOutcome(false, "Reached the end of the list in $appLabel.")
                }
            }

            AppStep.GoBack -> {
                val ok = service.performBackAction()
                if (ok) StepOutcome(true, "Went back.") else StepOutcome(false, "Unable to navigate back.")
            }
        }
    }

    private suspend fun performInAppSearch(
        service: JarvisAccessibilityService,
        initialScreen: JarvisAccessibilityService.CapturedScreen,
        appPackage: String,
        query: String,
        profile: LearnedAppProfile?
    ): JarvisAccessibilityService.CapturedScreen? {
        var screen = initialScreen
        var searchInput = UiTreeNavigator.findSearchInput(screen.snapshots, profile)

        if (searchInput == null) {
            val trigger = UiTreeNavigator.findSearchTrigger(screen.snapshots, profile) ?: return null
            if (!service.clickSnapshot(screen, trigger)) return null
            if (trigger.shortViewId.isNotBlank()) {
                uiMemoryStore.recordSuccessfulSearchTrigger(appPackage, trigger.shortViewId)
            }
            delay(700L)
            screen = service.captureActiveAppScreen(appPackage) ?: return null
            searchInput = UiTreeNavigator.findSearchInput(screen.snapshots, profile) ?: return null
        }

        if (searchInput.shortViewId.isNotBlank()) {
            uiMemoryStore.recordSuccessfulSearchInput(appPackage, searchInput.shortViewId)
        }
        if (!service.setTextOnSnapshot(screen, searchInput, query, submitIme = true)) {
            return null
        }

        delay(700L)
        var afterSubmit = service.captureActiveAppScreen(appPackage) ?: screen

        // Many apps (YouTube, RVX Music, YouTube Music) show autocomplete suggestions after ACTION_SET_TEXT
        // instead of immediately running search on ACTION_IME_ENTER. If the search box is still open/focused
        // and a matching suggestion row is visible right below it, tap that suggestion to execute search!
        val stillShowingFocusedSearchBox = afterSubmit.snapshots.any { it.isEditable && it.isFocused }
        if (stillShowingFocusedSearchBox) {
            val suggestion = UiTreeNavigator.findSearchSuggestionToSubmit(afterSubmit.snapshots, query)
            if (suggestion != null) {
                JarvisLog.d("APP_AUTO", "Tapping search suggestion \"${suggestion.label}\" to submit search in $appPackage")
                service.clickSnapshot(afterSubmit, suggestion)
                delay(950L)
                afterSubmit = service.captureActiveAppScreen(appPackage) ?: afterSubmit
            }
        }

        return afterSubmit
    }

    private suspend fun findTargetAcrossScrolls(
        service: JarvisAccessibilityService,
        startScreen: JarvisAccessibilityService.CapturedScreen,
        target: String,
        maxScrolls: Int,
        profile: LearnedAppProfile? = null
    ): Pair<JarvisAccessibilityService.CapturedScreen, UiNodeSnapshot>? {
        var current = startScreen
        for (attempt in 0..maxScrolls) {
            val match = UiTreeNavigator.findBestTargetNode(current.snapshots, target, excludeEditables = true)
                ?: UiTreeNavigator.findActionButton(current.snapshots, target, profile)
            if (match != null) {
                return current to match
            }
            if (attempt < maxScrolls) {
                val scrollable = UiTreeNavigator.findScrollableNode(current.snapshots) ?: break
                if (!service.scrollSnapshot(current, scrollable, forward = true)) break
                delay(550L)
                current = service.captureActiveAppScreen(current.packageName) ?: break
            }
        }
        return null
    }

    private fun findCreateButton(
        nodes: List<UiNodeSnapshot>,
        profile: LearnedAppProfile?
    ): UiNodeSnapshot? {
        val learnedIds = profile?.createTriggerIds?.map { it.lowercase() }.orEmpty()
        nodes.firstOrNull { node ->
            node.isEffectivelyClickable &&
                node.shortViewId.lowercase() in learnedIds &&
                !AppSecurityPolicy.isDangerousActionTarget(node)
        }?.let { return it }

        for (label in listOf("new note", "create", "new", "add note", "compose", "add")) {
            UiTreeNavigator.findActionButton(nodes, label, profile)?.let { return it }
        }
        return null
    }

    private suspend fun waitForAppScreen(
        service: JarvisAccessibilityService,
        expectedPackage: String?
    ): JarvisAccessibilityService.CapturedScreen? {
        repeat(15) {
            val screen = service.captureActiveAppScreen(expectedPackage)
            if (screen != null && screen.snapshots.isNotEmpty()) {
                if (expectedPackage == null || screen.packageName.equals(expectedPackage, ignoreCase = true)) {
                    return screen
                }
            }
            delay(250L)
        }
        return service.captureActiveAppScreen(expectedPackage)
    }

    private fun isStrongDirectMatch(nodeLabel: String, query: String, appLabel: String): Boolean {
        val cleanNode = nodeLabel.trim().lowercase()
        val cleanQuery = query.trim().lowercase()
        if (cleanNode.isEmpty() || cleanNode == appLabel.trim().lowercase()) return false
        return cleanNode == cleanQuery ||
            Regex("\\b${Regex.escape(cleanQuery)}\\b").containsMatchIn(cleanNode)
    }

    private fun securityRefusalMessage(label: String): String {
        val clean = label.ifBlank { "that action" }.take(40)
        return "Blocked for your security: \"$clean\" looks like a sensitive or destructive action, so please tap it yourself if you want to proceed."
    }

    companion object {
        private const val MAX_STEPS_PER_COMMAND = 6
    }
}
