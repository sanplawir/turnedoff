package com.turnedoff.app.voice

import java.util.Locale

data class UiNodeSnapshot(
    val index: Int,
    val packageName: String,
    val className: String,
    val text: String,
    val contentDescription: String,
    val viewIdResourceName: String,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isPassword: Boolean,
    val isFocused: Boolean,
    val boundsLeft: Int,
    val boundsTop: Int,
    val boundsRight: Int,
    val boundsBottom: Int,
    val clickableAncestorIndex: Int?
) {
    val label: String
        get() = text.ifBlank { contentDescription }.trim()

    val shortViewId: String
        get() = viewIdResourceName.substringAfter(":id/", viewIdResourceName).trim()

    val centerX: Int
        get() = (boundsLeft + boundsRight) / 2

    val centerY: Int
        get() = (boundsTop + boundsBottom) / 2

    val width: Int
        get() = (boundsRight - boundsLeft).coerceAtLeast(0)

    val height: Int
        get() = (boundsBottom - boundsTop).coerceAtLeast(0)

    val isEffectivelyClickable: Boolean
        get() = isClickable || clickableAncestorIndex != null
}

/**
 * Hardcoded security policy for JARVIS cross-app UI automation.
 * Prevents blind interaction with password fields, payment confirmations, package installers,
 * system permission dialogs, and destructive actions (delete/uninstall/reset/purchase).
 */
object AppSecurityPolicy {

    private val BLOCKED_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.samsung.android.packageinstaller",
        "com.miui.securitycenter",
        "com.android.vpndialogs"
    )

    private val BLOCKED_PACKAGE_FRAGMENTS = listOf(
        "keyguard",
        "lockscreen",
        "biometric",
        "credentialstorage",
        "wallet",
        "bank",
        "paypal",
        "gcash",
        "maya",
        "venmo",
        "cashapp",
        "authenticator",
        "1password",
        "bitwarden",
        "lastpass",
        "keepass"
    )

    private val DANGEROUS_ACTION_REGEX = Regex(
        "\\b(delete|erase|remove\\s+all|clear\\s+all|uninstall|format|factory\\s+reset|reset\\s+all|wipe|buy\\s+now|purchase|pay\\s+now|checkout|place\\s+order|confirm\\s+order|send\\s+money|transfer\\s+money|grant\\s+permission|allow\\s+all|sign\\s+out|log\\s+out|deactivate\\s+account)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isBlockedSensitivePackage(packageName: String): Boolean {
        val lower = packageName.trim().lowercase(Locale.US)
        if (lower.isEmpty()) return true
        if (lower in BLOCKED_PACKAGES) return true
        return BLOCKED_PACKAGE_FRAGMENTS.any { lower.contains(it) }
    }

    fun isSensitivePasswordField(node: UiNodeSnapshot): Boolean {
        if (node.isPassword) return true
        val idLower = node.shortViewId.lowercase(Locale.US)
        val descLower = node.contentDescription.lowercase(Locale.US)
        return idLower.contains("password") ||
            idLower.contains("passcode") ||
            idLower.contains("pin_entry") ||
            descLower.contains("password")
    }

    fun isDangerousActionTarget(node: UiNodeSnapshot): Boolean {
        val combined = "${node.text} ${node.contentDescription} ${node.shortViewId}".trim()
        if (combined.isBlank()) return false
        return DANGEROUS_ACTION_REGEX.containsMatchIn(combined)
    }

    fun isSafeToInteract(node: UiNodeSnapshot): Boolean {
        if (isBlockedSensitivePackage(node.packageName)) return false
        if (isSensitivePasswordField(node)) return false
        if (isDangerousActionTarget(node)) return false
        return true
    }
}

/**
 * Pure Kotlin UI-tree inspection, scoring, and element matching engine.
 * Works across any Android app (Notes, Keep, Settings, WhatsApp, Files, etc.)
 * using both live AccessibilityNodeInfo snapshots and learned [LearnedAppProfile] hints.
 */
object UiTreeNavigator {

    private val SEARCH_CUE_REGEX = Regex("\\b(search|find|query|filter|lookup)\\b", RegexOption.IGNORE_CASE)

    fun findSearchInput(
        nodes: List<UiNodeSnapshot>,
        profile: LearnedAppProfile? = null
    ): UiNodeSnapshot? {
        val editables = nodes.filter { it.isEditable && !AppSecurityPolicy.isSensitivePasswordField(it) }
        if (editables.isEmpty()) return null

        val learnedIds = profile?.searchInputIds?.map { it.lowercase(Locale.US) }.orEmpty()
        return editables.maxByOrNull { node ->
            var score = 0
            val id = node.shortViewId.lowercase(Locale.US)
            val desc = node.contentDescription.lowercase(Locale.US)
            val txt = node.text.lowercase(Locale.US)
            if (id.isNotEmpty() && id in learnedIds) score += 900
            if (node.isFocused) score += 260
            if (id.contains("search") || id.contains("query") || id.contains("find") || id.contains("filter")) score += 450
            if (SEARCH_CUE_REGEX.containsMatchIn(desc) || SEARCH_CUE_REGEX.containsMatchIn(txt)) score += 380
            if (node.boundsTop in 0..550) score += 120
            score
        }?.takeIf { node ->
            val id = node.shortViewId.lowercase(Locale.US)
            val combined = "$id ${node.contentDescription} ${node.text}"
            node.isFocused ||
                id in learnedIds ||
                SEARCH_CUE_REGEX.containsMatchIn(combined) ||
                editables.size == 1
        }
    }

    fun findSearchTrigger(
        nodes: List<UiNodeSnapshot>,
        profile: LearnedAppProfile? = null
    ): UiNodeSnapshot? {
        val learnedIds = profile?.searchTriggerIds?.map { it.lowercase(Locale.US) }.orEmpty()
        val candidates = nodes.filter { node ->
            node.isEffectivelyClickable &&
                !node.isEditable &&
                !AppSecurityPolicy.isSensitivePasswordField(node) &&
                !AppSecurityPolicy.isDangerousActionTarget(node)
        }
        if (candidates.isEmpty()) return null

        return candidates.mapNotNull { node ->
            var score = 0
            val id = node.shortViewId.lowercase(Locale.US)
            val desc = node.contentDescription.lowercase(Locale.US)
            val txt = node.text.lowercase(Locale.US)

            if (id.isNotEmpty() && id in learnedIds) score += 1000
            if (id.contains("search") || id.contains("action_search") || id.contains("menu_search")) score += 600
            if (desc == "search" || txt == "search") score += 550
            else if (SEARCH_CUE_REGEX.containsMatchIn(desc) || SEARCH_CUE_REGEX.containsMatchIn(txt)) score += 420

            // Top bar search buttons / search bars usually sit in top half of screen
            if (score > 0 && node.boundsTop in 0..480) score += 100
            if (score > 0) node to score else null
        }.maxByOrNull { it.second }?.first
    }

    /**
     * Finds the best matching UI node for [targetQuery] (e.g. a note title "steam app", contact, or item).
     * Excludes editable search fields by default so JARVIS taps the actual result item instead of re-tapping the search input!
     */
    fun findBestTargetNode(
        nodes: List<UiNodeSnapshot>,
        targetQuery: String,
        excludeEditables: Boolean = true
    ): UiNodeSnapshot? {
        val cleanQuery = targetQuery.trim()
        if (cleanQuery.isBlank()) return null
        val lowerQuery = cleanQuery.lowercase(Locale.US)
        val queryTokens = tokenize(lowerQuery)

        val candidates = nodes.filter { node ->
            (!excludeEditables || !node.isEditable) &&
                AppSecurityPolicy.isSafeToInteract(node) &&
                (node.text.isNotBlank() || node.contentDescription.isNotBlank())
        }

        return candidates.mapNotNull { node ->
            val score = scoreTextMatch(
                node = node,
                lowerQuery = lowerQuery,
                queryTokens = queryTokens
            )
            if (score >= 180) node to score else null
        }.maxByOrNull { it.second }?.first
    }

    fun findEditableInput(
        nodes: List<UiNodeSnapshot>,
        fieldHint: String? = null
    ): UiNodeSnapshot? {
        val editables = nodes.filter { it.isEditable && !AppSecurityPolicy.isSensitivePasswordField(it) }
        if (editables.isEmpty()) return null
        val hintLower = fieldHint?.trim()?.lowercase(Locale.US).orEmpty()

        return editables.maxByOrNull { node ->
            var score = 0
            if (node.isFocused) score += 200
            if (hintLower.isNotBlank()) {
                val combined = "${node.text} ${node.contentDescription} ${node.shortViewId}".lowercase(Locale.US)
                if (combined.contains(hintLower)) score += 600
            }
            // Larger area edit fields are usually main note/message composers rather than tiny search boxes
            val areaScore = ((node.width.toLong() * node.height.toLong()) / 20_000L).toInt().coerceAtMost(150)
            score + areaScore
        }
    }

    fun findActionButton(
        nodes: List<UiNodeSnapshot>,
        actionLabel: String,
        profile: LearnedAppProfile? = null
    ): UiNodeSnapshot? {
        val clean = actionLabel.trim()
        if (clean.isBlank()) return null
        val lower = clean.lowercase(Locale.US)
        val tokens = tokenize(lower)
        val learnedControlId = profile?.knownControls?.get(lower)?.lowercase(Locale.US)

        val candidates = nodes.filter { node ->
            node.isEffectivelyClickable &&
                !AppSecurityPolicy.isSensitivePasswordField(node)
        }

        val best = candidates.mapNotNull { node ->
            var score = scoreTextMatch(node, lower, tokens)
            val idLower = node.shortViewId.lowercase(Locale.US)
            if (!learnedControlId.isNullOrBlank() && idLower == learnedControlId) {
                score += 800
            }
            if (idLower.isNotEmpty() && tokens.isNotEmpty() && tokens.all { idLower.contains(it) }) {
                score += 320
            }
            if (score >= 160) node to score else null
        }.maxByOrNull { it.second }?.first ?: return null

        return if (AppSecurityPolicy.isDangerousActionTarget(best)) null else best
    }

    fun findScrollableNode(nodes: List<UiNodeSnapshot>): UiNodeSnapshot? {
        return nodes
            .filter { it.isScrollable }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
    }

    private val PAUSE_CUE_REGEX = Regex(
        "^(?:pause|pause\\s+(?:video|song|track|music|audio|playback|media))$",
        RegexOption.IGNORE_CASE
    )
    private val PLAY_EXACT_CUE_REGEX = Regex(
        "^(?:play|play\\s+(?:song|track|video|music|audio|all|now|top\\s+result|mix|this))$",
        RegexOption.IGNORE_CASE
    )
    private val PLAY_EXCLUDED_REGEX = Regex(
        "\\b(play\\s+store|playlist|autoplay|auto-play|display|replay|gameplay|player\\s+settings|play\\s+next|add\\s+to\\s+playlist|google\\s+play)\\b",
        RegexOption.IGNORE_CASE
    )
    private val BOTTOM_NAV_LABELS = setOf(
        "home", "shorts", "explore", "library", "subscriptions", "you",
        "samples", "search", "upgrade", "premium", "create", "profile"
    )
    private val AD_OR_CHROME_REGEX = Regex(
        "\\b(sponsored|advertisement|visit\\s+advertiser|install\\s+now|clear\\s+query|voice\\s+search|navigate\\s+up|go\\s+back|filter\\s+options|more\\s+options|action\\s+menu)\\b",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns true if the active media player screen already exposes a Pause button (active playback).
     */
    fun isMediaAlreadyPlaying(nodes: List<UiNodeSnapshot>): Boolean {
        return nodes.any { node ->
            node.isEffectivelyClickable &&
                !node.isEditable &&
                (PAUSE_CUE_REGEX.matches(node.contentDescription.trim()) ||
                    PAUSE_CUE_REGEX.matches(node.text.trim()))
        }
    }

    /**
     * Finds a dedicated Play button on a media result or player screen (e.g., "Play", "Play song",
     * "Play video", "Play all", or viewId `play_button` / `fab_play`).
     * Excludes "Play Store", "Playlist", "Autoplay", "Replay", and dangerous actions.
     */
    fun findMediaPlayButton(nodes: List<UiNodeSnapshot>): UiNodeSnapshot? {
        val candidates = nodes.filter { node ->
            node.isEffectivelyClickable &&
                !node.isEditable &&
                AppSecurityPolicy.isSafeToInteract(node)
        }
        if (candidates.isEmpty()) return null

        return candidates.mapNotNull { node ->
            val txt = node.text.trim()
            val desc = node.contentDescription.trim()
            val id = node.shortViewId.lowercase(Locale.US)
            val combined = "$txt $desc $id".trim()
            if (combined.isBlank() || PLAY_EXCLUDED_REGEX.containsMatchIn(combined)) {
                return@mapNotNull null
            }

            var score = 0
            if (PLAY_EXACT_CUE_REGEX.matches(desc) || PLAY_EXACT_CUE_REGEX.matches(txt)) {
                score += 800
            } else if (desc.lowercase(Locale.US).startsWith("play ") && desc.length <= 42) {
                score += 560
            } else if (txt.lowercase(Locale.US).startsWith("play ") && txt.length <= 28) {
                score += 500
            }
            if (id.contains("play_button") || id.contains("btn_play") || id.contains("button_play") || id.contains("fab_play")) {
                score += 650
            } else if (id == "play" || id == "player_play_pause_button" || id == "play_pause_button") {
                // Only click a generic play_pause button if we aren't already showing "Pause"
                if (!PAUSE_CUE_REGEX.matches(desc) && !PAUSE_CUE_REGEX.matches(txt)) {
                    score += 420
                }
            }
            // Prefer primary content Play buttons over tiny corner chrome
            if (score > 0 && node.boundsTop in 160..2100) score += 80
            if (score >= 400) node to score else null
        }.maxByOrNull { it.second }?.first
    }

    /**
     * Finds the best clickable song/video result card on a media search results screen
     * (YouTube, RVX Music, YouTube Music, Spotify, etc.).
     *
     * Strictly avoids re-tapping the top search box, bottom navigation tabs, or ads.
     * Falls back to the first organic media result card below the search bar if speech recognition
     * had a minor spelling slip (e.g. artist name misspelled while results are already displayed).
     */
    fun findBestMediaResultNode(
        nodes: List<UiNodeSnapshot>,
        song: String,
        artist: String? = null,
        rawSearchQuery: String? = null
    ): UiNodeSnapshot? {
        val cleanSong = song.trim().lowercase(Locale.US)
        val cleanArtist = artist?.trim()?.lowercase(Locale.US).orEmpty()
        val fullQuery = listOf(cleanSong, cleanArtist).filter { it.isNotBlank() }.joinToString(" ")
        val rawLower = rawSearchQuery?.trim()?.lowercase(Locale.US).orEmpty()
        val songTokens = tokenize(cleanSong)
        val artistTokens = tokenize(cleanArtist)

        val eligible = nodes.filter { node ->
            !node.isEditable &&
                node.isEffectivelyClickable &&
                AppSecurityPolicy.isSafeToInteract(node) &&
                !isSearchToolbarOrChromeNode(node, rawLower, fullQuery)
        }
        if (eligible.isEmpty()) return null

        // Pass 1: Score by song + artist match
        val scored = eligible.mapNotNull { node ->
            val combinedText = "${node.text} ${node.contentDescription}".trim().lowercase(Locale.US)
            if (combinedText.isBlank()) return@mapNotNull null

            var score = 0
            val matchesSongExact = cleanSong.isNotBlank() &&
                (combinedText == cleanSong || Regex("\\b${Regex.escape(cleanSong)}\\b").containsMatchIn(combinedText))
            val matchesSongTokens = songTokens.isNotEmpty() && songTokens.all { combinedText.contains(it) }
            val matchesArtistExact = cleanArtist.isNotBlank() &&
                Regex("\\b${Regex.escape(cleanArtist)}\\b").containsMatchIn(combinedText)
            val matchedArtistTokens = artistTokens.count { combinedText.contains(it) }

            if (matchesSongExact && matchesArtistExact) {
                score += 1200
            } else {
                if (matchesSongExact) score += 620
                else if (matchesSongTokens) score += 460
                else if (songTokens.isNotEmpty()) {
                    val m = songTokens.count { combinedText.contains(it) }
                    if (m > 0) score += (m * 240) / songTokens.size
                }

                if (matchesArtistExact) score += 450
                else if (matchedArtistTokens > 0 && artistTokens.isNotEmpty()) {
                    score += (matchedArtistTokens * 220) / artistTokens.size
                }
            }

            if (score > 0) {
                // Boost cards in the main result viewport (below search bar & filter chips)
                if (node.boundsTop >= 240) score += 120
                if (node.boundsTop in 240..1200) score += 60
                // Prefer media result items over short filter chips like "Songs" or "Videos"
                if (combinedText.length >= 6) score += 40
                node to score
            } else {
                null
            }
        }

        scored.maxByOrNull { it.second }?.let { return it.first }

        // Pass 2: Fallback to first substantial organic media card below the search bar & filter chips
        return eligible
            .filter { node ->
                val lbl = node.label
                lbl.length >= 6 &&
                    node.boundsTop >= 260 &&
                    node.boundsTop <= 1650 &&
                    (node.height >= 72 || node.width >= 300)
            }
            .minByOrNull { it.boundsTop }
    }

    /**
     * Finds the best clickable search-suggestion row when an app shows an autocomplete dropdown
     * after entering text in a search box (e.g., YouTube / RVX Music / YouTube Music).
     */
    fun findSearchSuggestionToSubmit(
        nodes: List<UiNodeSnapshot>,
        query: String
    ): UiNodeSnapshot? {
        val cleanQuery = query.trim().lowercase(Locale.US)
        if (cleanQuery.isBlank()) return null
        val tokens = tokenize(cleanQuery)

        val candidates = nodes.filter { node ->
            !node.isEditable &&
                node.isEffectivelyClickable &&
                AppSecurityPolicy.isSafeToInteract(node) &&
                node.boundsTop >= 180 &&
                node.boundsTop <= 1300 &&
                node.label.isNotBlank() &&
                node.label.lowercase(Locale.US) !in BOTTOM_NAV_LABELS &&
                !AD_OR_CHROME_REGEX.containsMatchIn("${node.text} ${node.contentDescription}")
        }
        if (candidates.isEmpty()) return null

        return candidates.mapNotNull { node ->
            val lbl = node.label.lowercase(Locale.US)
            var score = 0
            if (lbl == cleanQuery) score += 900
            else if (lbl.contains(cleanQuery)) score += 650
            else if (tokens.isNotEmpty()) {
                val matched = tokens.count { lbl.contains(it) }
                if (matched > 0) score += (matched * 400) / tokens.size
            }
            if (score > 0) {
                // Strongly prefer the topmost suggestion right under the search bar
                score += (1200 - node.boundsTop).coerceIn(0, 300) / 3
                node to score
            } else {
                null
            }
        }.maxByOrNull { it.second }?.first
    }

    private fun isSearchToolbarOrChromeNode(
        node: UiNodeSnapshot,
        rawSearchQueryLower: String,
        fullQueryLower: String
    ): Boolean {
        val txt = node.text.trim().lowercase(Locale.US)
        val desc = node.contentDescription.trim().lowercase(Locale.US)
        val id = node.shortViewId.lowercase(Locale.US)
        val combined = "$txt $desc $id"

        if (txt in BOTTOM_NAV_LABELS || desc in BOTTOM_NAV_LABELS) return true
        if (AD_OR_CHROME_REGEX.containsMatchIn(combined)) return true
        if (id.contains("search_box") || id.contains("search_bar") || id.contains("search_edit") || id.contains("search_src_text")) {
            return true
        }
        // Top search bar echo (e.g., YouTube search header at top of screen showing the query text)
        if (node.boundsTop in 0..220) {
            if (txt == rawSearchQueryLower || txt == fullQueryLower || desc.contains("search")) {
                return true
            }
        }
        return false
    }

    /**
     * Produces a compact, privacy-safe numbered menu of safe controls on the current screen
     * for optional on-device LLM disambiguation when deterministic matching is unsure.
     */
    fun formatCompactScreenMenuForLlm(
        nodes: List<UiNodeSnapshot>,
        maxItems: Int = 15
    ): Pair<String, Map<Int, UiNodeSnapshot>> {
        val safeControls = nodes.filter { node ->
            (node.isEffectivelyClickable || node.isEditable) &&
                AppSecurityPolicy.isSafeToInteract(node) &&
                (node.label.isNotBlank() || node.shortViewId.isNotBlank())
        }.take(maxItems)

        val map = linkedMapOf<Int, UiNodeSnapshot>()
        val menu = buildString {
            safeControls.forEachIndexed { idx, node ->
                map[idx] = node
                val kind = when {
                    node.isEditable -> "Input"
                    node.className.contains("Button", ignoreCase = true) -> "Button"
                    else -> "Item"
                }
                val textPart = node.label.replace(Regex("\\s+"), " ").take(48)
                val idPart = node.shortViewId.take(28)
                append("[$idx] $kind")
                if (textPart.isNotBlank()) append(" \"$textPart\"")
                if (idPart.isNotBlank()) append(" ($idPart)")
                appendLine()
            }
        }.trim()
        return menu to map
    }

    private fun scoreTextMatch(
        node: UiNodeSnapshot,
        lowerQuery: String,
        queryTokens: List<String>
    ): Int {
        val texts = listOf(node.text, node.contentDescription)
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }

        var bestTextScore = 0
        for (candidate in texts) {
            var s = when {
                candidate == lowerQuery -> 1000
                candidate.startsWith(lowerQuery) -> 760
                Regex("\\b${Regex.escape(lowerQuery)}\\b").containsMatchIn(candidate) -> 660
                candidate.contains(lowerQuery) -> 500
                queryTokens.isNotEmpty() && queryTokens.all { candidate.contains(it) } -> 420
                queryTokens.isNotEmpty() -> {
                    val matched = queryTokens.count { candidate.contains(it) }
                    if (matched > 0) (matched * 180) / queryTokens.size else 0
                }
                else -> 0
            }
            // Prefer concise titles over giant multi-paragraph body text
            if (s > 0 && candidate.length <= lowerQuery.length + 24) {
                s += 80
            }
            if (s > bestTextScore) bestTextScore = s
        }

        if (bestTextScore <= 0) return 0
        if (node.isEffectivelyClickable) bestTextScore += 120
        // Slight boost for items below the top search toolbar (y > 220)
        if (node.boundsTop > 220) bestTextScore += 40
        return bestTextScore
    }

    private fun tokenize(text: String): List<String> =
        text.split(Regex("[^a-z0-9]+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
}
