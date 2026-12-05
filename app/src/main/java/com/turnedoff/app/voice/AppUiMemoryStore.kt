package com.turnedoff.app.voice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class LearnedAppProfile(
    val packageName: String,
    val appLabel: String = "",
    val searchTriggerIds: List<String> = emptyList(),
    val searchInputIds: List<String> = emptyList(),
    val createTriggerIds: List<String> = emptyList(),
    val knownControls: Map<String, String> = emptyMap(),
    val lastUpdatedAt: Long = 0L
)

/**
 * Self-learning structural UI memory for third-party Android apps.
 *
 * Reads live view hierarchies (resource IDs and widget roles) to learn how each app structures
 * its search bar, search input, create/new button, and navigation controls across updates—
 * WITHOUT ever persisting user note content, chat messages, or password fields.
 */
class AppUiMemoryStore(private val storageFile: File) {

    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, FILE_NAME)
    )

    private val lock = Any()
    private val profiles = linkedMapOf<String, LearnedAppProfile>()

    init {
        loadFromDisk()
    }

    fun getProfile(packageName: String): LearnedAppProfile? = synchronized(lock) {
        profiles[packageName.trim()]
    }

    fun getLearnedAppCount(): Int = synchronized(lock) {
        profiles.size
    }

    fun clearAll() = synchronized(lock) {
        profiles.clear()
        runCatching { storageFile.delete() }
    }

    /**
     * Automatically learns structural UI controls (search triggers, search boxes, create/new triggers,
     * and safe named controls) from an active app's UI tree.
     */
    fun learnFromUiTree(
        packageName: String,
        appLabel: String,
        nodes: List<UiNodeSnapshot>,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val pkg = packageName.trim()
        if (pkg.isBlank() || AppSecurityPolicy.isBlockedSensitivePackage(pkg)) return

        synchronized(lock) {
            val existing = profiles[pkg] ?: LearnedAppProfile(packageName = pkg, appLabel = appLabel)
            val searchTriggers = existing.searchTriggerIds.toMutableSet()
            val searchInputs = existing.searchInputIds.toMutableSet()
            val createTriggers = existing.createTriggerIds.toMutableSet()
            val controls = existing.knownControls.toMutableMap()

            for (node in nodes) {
                if (node.packageName != pkg) continue
                if (AppSecurityPolicy.isSensitivePasswordField(node)) continue
                if (AppSecurityPolicy.isDangerousActionTarget(node)) continue

                val shortId = node.shortViewId
                val lowerId = shortId.lowercase(Locale.US)
                val lowerLabel = node.label.lowercase(Locale.US)

                if (shortId.isNotBlank()) {
                    if (node.isEditable && (lowerId.contains("search") || lowerId.contains("query") || lowerId.contains("find") || lowerLabel.contains("search"))) {
                        searchInputs += shortId
                    } else if (node.isEffectivelyClickable && !node.isEditable && (lowerId.contains("search") || lowerLabel == "search" || lowerLabel.startsWith("search "))) {
                        searchTriggers += shortId
                    } else if (node.isEffectivelyClickable && (lowerId.contains("fab") || lowerId.contains("create") || lowerId.contains("new_note") || lowerId.contains("add_") || lowerLabel in CREATE_LABELS)) {
                        createTriggers += shortId
                    }

                    // Store short safe structural button labels -> view IDs (skip long user content)
                    if (node.isEffectivelyClickable && !node.isEditable && lowerLabel.length in 2..28 && !lowerLabel.contains('\n')) {
                        controls[lowerLabel] = shortId
                    }
                }
            }

            // Cap stored controls per app so disk size stays tiny and bounded
            val trimmedControls = controls.entries.take(MAX_CONTROLS_PER_APP).associate { it.key to it.value }
            profiles[pkg] = existing.copy(
                appLabel = appLabel.ifBlank { existing.appLabel },
                searchTriggerIds = searchTriggers.take(MAX_IDS_PER_ROLE),
                searchInputIds = searchInputs.take(MAX_IDS_PER_ROLE),
                createTriggerIds = createTriggers.take(MAX_IDS_PER_ROLE),
                knownControls = trimmedControls,
                lastUpdatedAt = nowMillis
            )
            saveToDisk()
        }
    }

    fun recordSuccessfulSearchTrigger(packageName: String, shortViewId: String) {
        if (packageName.isBlank() || shortViewId.isBlank()) return
        synchronized(lock) {
            val existing = profiles[packageName] ?: LearnedAppProfile(packageName = packageName)
            val updated = (listOf(shortViewId) + existing.searchTriggerIds).distinct().take(MAX_IDS_PER_ROLE)
            profiles[packageName] = existing.copy(
                searchTriggerIds = updated,
                lastUpdatedAt = System.currentTimeMillis()
            )
            saveToDisk()
        }
    }

    fun recordSuccessfulSearchInput(packageName: String, shortViewId: String) {
        if (packageName.isBlank() || shortViewId.isBlank()) return
        synchronized(lock) {
            val existing = profiles[packageName] ?: LearnedAppProfile(packageName = packageName)
            val updated = (listOf(shortViewId) + existing.searchInputIds).distinct().take(MAX_IDS_PER_ROLE)
            profiles[packageName] = existing.copy(
                searchInputIds = updated,
                lastUpdatedAt = System.currentTimeMillis()
            )
            saveToDisk()
        }
    }

    private fun loadFromDisk() {
        if (!storageFile.exists()) return
        runCatching {
            val raw = storageFile.readText()
            if (raw.isBlank()) return
            val root = JSONObject(raw)
            val arr = root.optJSONArray("profiles") ?: return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pkg = obj.optString("packageName").trim()
                if (pkg.isEmpty()) continue
                val controlsObj = obj.optJSONObject("knownControls")
                val controls = linkedMapOf<String, String>()
                if (controlsObj != null) {
                    val keys = controlsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        controls[k] = controlsObj.optString(k)
                    }
                }
                profiles[pkg] = LearnedAppProfile(
                    packageName = pkg,
                    appLabel = obj.optString("appLabel"),
                    searchTriggerIds = obj.optJSONArray("searchTriggerIds").toStringList(),
                    searchInputIds = obj.optJSONArray("searchInputIds").toStringList(),
                    createTriggerIds = obj.optJSONArray("createTriggerIds").toStringList(),
                    knownControls = controls,
                    lastUpdatedAt = obj.optLong("lastUpdatedAt", 0L)
                )
            }
        }
    }

    private fun saveToDisk() {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val arr = JSONArray()
            for (profile in profiles.values.take(MAX_APP_PROFILES)) {
                val obj = JSONObject().apply {
                    put("packageName", profile.packageName)
                    put("appLabel", profile.appLabel)
                    put("searchTriggerIds", JSONArray(profile.searchTriggerIds))
                    put("searchInputIds", JSONArray(profile.searchInputIds))
                    put("createTriggerIds", JSONArray(profile.createTriggerIds))
                    put("knownControls", JSONObject(profile.knownControls))
                    put("lastUpdatedAt", profile.lastUpdatedAt)
                }
                arr.put(obj)
            }
            val root = JSONObject().apply { put("profiles", arr) }
            storageFile.writeText(root.toString())
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotBlank() } }
    }

    companion object {
        private const val FILE_NAME = "jarvis_app_ui_memory.json"
        private const val MAX_APP_PROFILES = 60
        private const val MAX_IDS_PER_ROLE = 8
        private const val MAX_CONTROLS_PER_APP = 32
        private val CREATE_LABELS = setOf("new", "new note", "create", "add", "compose", "add note", "write")
    }
}
