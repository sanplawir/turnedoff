package com.turnedoff.app.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import java.net.URLEncoder
import java.util.Locale

sealed class DeviceCommand {
    data class OpenApp(val appQuery: String) : DeviceCommand()
    data class AppTask(val appQuery: String?, val steps: List<AppStep>) : DeviceCommand()
    data class PlayMusic(val song: String, val artist: String? = null, val appHint: String? = null) : DeviceCommand()
    data class DialCall(val target: String, val isPhoneNumber: Boolean) : DeviceCommand()
    data class SearchYouTube(val query: String) : DeviceCommand()
    data class SearchGoogle(val query: String) : DeviceCommand()
    data class SearchSpotify(val query: String) : DeviceCommand()
    data class SearchMaps(val query: String) : DeviceCommand()
    data class Flashlight(val turnOn: Boolean) : DeviceCommand()
    data class SetTimer(val seconds: Int, val label: String?) : DeviceCommand()
    data class SetAlarm(val hour24: Int, val minute: Int, val label: String?) : DeviceCommand()
    data class MediaControl(val action: MediaAction) : DeviceCommand()
    data class OpenSystemPanel(val panel: SystemPanel) : DeviceCommand()
    data object OpenCamera : DeviceCommand()
}

enum class MediaAction { PLAY, PAUSE, NEXT, PREVIOUS }

enum class SystemPanel(val displayName: String) {
    WIFI("Wi-Fi Settings"),
    BLUETOOTH("Bluetooth Settings"),
    SETTINGS("Settings"),
    SOUND("Sound Settings"),
    DISPLAY("Display Settings"),
    BATTERY("Battery Settings")
}

data class DeviceCommandResult(
    val executed: Boolean,
    val displayMessage: String,
    val spokenMessage: String,
    val launchedPackage: String? = null,
    val launchedAppLabel: String? = null,
    val openedViaSearchIntent: Boolean = false,
    val needsPostLaunchPlayAutomation: Boolean = false
)

/**
 * Wake-gated, permission-checked Android device command parser & executor.
 *
 * Security & User-Control Guarantees:
 * - Only invoked from JarvisVoiceService AFTER the user explicitly summoned the JARVIS popup
 *   via "Jarvis Assemble" (never from passive background standby or unprompted LLM output).
 * - Strictly checks [deviceControlPermitted] (user's explicit Device Control toggle) before
 *   executing any app launch, search, or device action.
 * - Supports TWO understanding layers:
 *   Layer 1: Natural-language NLU + SpokenTextNormalizer ("set an alarm for 7 in the morning",
 *            "i wanna watch funny cats on youtube", "give me a 5 minute timer", etc.).
 *   Layer 2: Semantic [[ACTION:...]] tag extraction from the on-device LLM for indirect phrasing.
 */
class JarvisDeviceCommandExecutor(private val context: Context) {

    fun execute(command: DeviceCommand, deviceControlPermitted: Boolean): DeviceCommandResult {
        if (!deviceControlPermitted) {
            val msg = "Device Control is turned off. Enable \"Allow JARVIS Device Control\" in the JARVIS tab to let me open apps or control your device."
            return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }

        return when (command) {
            is DeviceCommand.PlayMusic -> executePlayMusic(command)
            is DeviceCommand.DialCall -> executeDialCall(command)
            is DeviceCommand.SearchYouTube -> executeYouTubeSearch(command.query)
            is DeviceCommand.SearchGoogle -> executeGoogleSearch(command.query)
            is DeviceCommand.SearchSpotify -> executeSpotifySearch(command.query)
            is DeviceCommand.SearchMaps -> executeMapsSearch(command.query)
            is DeviceCommand.Flashlight -> executeFlashlight(command.turnOn)
            is DeviceCommand.SetTimer -> executeSetTimer(command.seconds, command.label)
            is DeviceCommand.SetAlarm -> executeSetAlarm(command.hour24, command.minute, command.label)
            is DeviceCommand.MediaControl -> executeMediaControl(command.action)
            is DeviceCommand.OpenSystemPanel -> executeSystemPanel(command.panel)
            is DeviceCommand.OpenCamera -> executeOpenCamera()
            is DeviceCommand.OpenApp -> executeOpenApp(command.appQuery)
            is DeviceCommand.AppTask -> {
                val msg = "Use AppAutomationEngine for cross-app UI tasks."
                DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
            }
        }
    }

    internal fun buildPlayMusicIntents(cmd: DeviceCommand.PlayMusic): List<Pair<String, Intent>> {
        val song = cmd.song.trim()
        val artist = cmd.artist?.trim().orEmpty()
        val fullQuery = if (artist.isNotEmpty()) "$song by $artist" else song
        val searchQuery = if (artist.isNotEmpty()) "$song $artist" else song
        val encoded = URLEncoder.encode(searchQuery, "UTF-8")
        val hintLower = cmd.appHint?.trim()?.lowercase(Locale.US)

        // Dynamically resolve any user-named app (e.g. "RVX Music", "YouTube", "VLC", "Musicolet", "Spotify")
        val resolvedHintApp = if (!hintLower.isNullOrBlank() && hintLower != "music") {
            resolveInstalledApp(hintLower)?.takeUnless { (pkg, label) ->
                // Never let "youtube" accidentally resolve to YouTube Music / RVX Music
                hintLower == "youtube" &&
                    (pkg.contains("music", ignoreCase = true) || label.contains("music", ignoreCase = true))
            }
        } else {
            null
        }
        val resolvedHintPkg = resolvedHintApp?.first

        fun mediaSearchIntent(targetPkg: String?): Intent =
            Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                if (!targetPkg.isNullOrBlank()) setPackage(targetPkg)
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                putExtra(android.app.SearchManager.QUERY, searchQuery)
                putExtra(MediaStore.EXTRA_MEDIA_TITLE, song)
                if (artist.isNotEmpty()) {
                    putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

        val candidates = mutableListOf<Pair<String, Intent>>()

        // 0. If user explicitly named an installed app (e.g., "in RVX Music" or "on YouTube"), target IT first!
        if (!resolvedHintPkg.isNullOrBlank()) {
            val isStandardYoutubeVideo = resolvedHintPkg == PKG_YOUTUBE ||
                (hintLower == "youtube" && !resolvedHintPkg.contains("music", ignoreCase = true))

            if (isStandardYoutubeVideo) {
                val ytSearch = Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(resolvedHintPkg)
                    putExtra(android.app.SearchManager.QUERY, searchQuery)
                    putExtra("query", searchQuery)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                candidates += "YOUTUBE_SEARCH($resolvedHintPkg)" to ytSearch
                candidates += "MEDIA_PLAY_FROM_SEARCH($resolvedHintPkg)" to mediaSearchIntent(resolvedHintPkg)
            } else {
                candidates += "MEDIA_PLAY_FROM_SEARCH($resolvedHintPkg)" to mediaSearchIntent(resolvedHintPkg)
                if (resolvedHintPkg.contains("youtube.music", ignoreCase = true) ||
                    resolvedHintPkg.contains("rvx", ignoreCase = true) ||
                    resolvedHintPkg.contains("revanced", ignoreCase = true)
                ) {
                    val rvxDeepLink = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://music.youtube.com/search?q=$encoded")
                    ).apply {
                        setPackage(resolvedHintPkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    candidates += "DEEP_LINK(yt_music_pkg:$resolvedHintPkg)" to rvxDeepLink
                }
                val directLaunch = context.packageManager.getLaunchIntentForPackage(resolvedHintPkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
                if (directLaunch != null) {
                    candidates += "DIRECT_LAUNCH($resolvedHintPkg)" to directLaunch
                }
            }
        }

        val orderedPackages = when (hintLower) {
            "spotify" -> listOf(PKG_SPOTIFY)
            "youtube music" -> listOf(PKG_YOUTUBE_MUSIC, PKG_RVX_MUSIC, PKG_REVANCED_MUSIC)
            "rvx music", "revanced music" -> listOf(PKG_RVX_MUSIC, PKG_REVANCED_MUSIC, PKG_YOUTUBE_MUSIC)
            "youtube" -> listOf(PKG_YOUTUBE)
            "apple music" -> listOf(PKG_APPLE_MUSIC)
            "amazon music" -> listOf(PKG_AMAZON_MUSIC)
            null, "music" -> listOf(
                PKG_SPOTIFY,
                PKG_YOUTUBE_MUSIC,
                PKG_RVX_MUSIC,
                PKG_REVANCED_MUSIC,
                PKG_APPLE_MUSIC,
                PKG_AMAZON_MUSIC,
                PKG_SAMSUNG_MUSIC
            )
            else -> emptyList()
        }.filter { it != resolvedHintPkg }

        // 1. Targeted MEDIA_PLAY_FROM_SEARCH (or ACTION_SEARCH for YouTube) for known music/media packages
        for (pkg in orderedPackages) {
            if (pkg == PKG_YOUTUBE) {
                val ytSearch = Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(android.app.SearchManager.QUERY, searchQuery)
                    putExtra("query", searchQuery)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                candidates += "YOUTUBE_SEARCH($pkg)" to ytSearch
            }
            candidates += "MEDIA_PLAY_FROM_SEARCH($pkg)" to mediaSearchIntent(pkg)
        }

        // 2. Untargeted MEDIA_PLAY_FROM_SEARCH (device default music player; concrete package resolved before launch!)
        if (hintLower == null || hintLower == "music") {
            candidates += "MEDIA_PLAY_FROM_SEARCH(default)" to mediaSearchIntent(null)
        }

        // 3. Deep-link fallbacks: spotify:search:..., YouTube Music search URL, YouTube web search
        val preferYtMusic = hintLower == "youtube music" || hintLower == "rvx music" || hintLower == "revanced music"
        val preferYtVideo = hintLower == "youtube"
        val spotifyDeepLink = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${Uri.encode(searchQuery)}")).apply {
            setPackage(PKG_SPOTIFY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ytMusicAppLink = Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=$encoded")).apply {
            setPackage(resolvedHintPkg ?: PKG_YOUTUBE_MUSIC)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ytVideoWebLink = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ytMusicWebLink = Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=$encoded")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val spotifyWebLink = Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com/search/$encoded")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        when {
            preferYtVideo -> {
                candidates += "DEEP_LINK(yt_video_web:$fullQuery)" to ytVideoWebLink
            }
            preferYtMusic -> {
                candidates += "DEEP_LINK(yt_music_app:$fullQuery)" to ytMusicAppLink
                candidates += "DEEP_LINK(yt_music_web:$fullQuery)" to ytMusicWebLink
                candidates += "DEEP_LINK(spotify_uri:$fullQuery)" to spotifyDeepLink
            }
            else -> {
                candidates += "DEEP_LINK(spotify_uri:$fullQuery)" to spotifyDeepLink
                candidates += "DEEP_LINK(yt_music_app:$fullQuery)" to ytMusicAppLink
                candidates += "DEEP_LINK(yt_music_web:$fullQuery)" to ytMusicWebLink
                candidates += "DEEP_LINK(spotify_web:$fullQuery)" to spotifyWebLink
            }
        }

        return candidates
    }

    private fun resolveActivitySafe(intent: Intent): android.content.pm.ResolveInfo? {
        val pm = context.packageManager
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, 0)
            }
        } catch (t: Throwable) {
            JarvisLog.e("ACTION_CHOSEN", "resolveActivity threw for action=${intent.action} pkg=${intent.`package`}", t)
            null
        }
    }

    private fun queryIntentActivitiesSafe(intent: Intent): List<android.content.pm.ResolveInfo> {
        val pm = context.packageManager
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        } catch (t: Throwable) {
            JarvisLog.e("ACTION_CHOSEN", "queryIntentActivities threw for action=${intent.action}", t)
            emptyList()
        }
    }

    /**
     * Prevents launching Android's "Android System" ResolverActivity chooser sheet!
     * If an untargeted intent resolves to `android` / `ResolverActivity`, inspects concrete handlers
     * and binds the intent directly to the best matching music/media package.
     */
    private fun bindConcreteTargetIfChooser(
        intent: Intent,
        resolved: android.content.pm.ResolveInfo,
        appHint: String?
    ): Pair<Intent, String?> {
        val pkg = resolved.activityInfo?.packageName
        val actName = resolved.activityInfo?.name.orEmpty()
        val isChooser = pkg == "android" || actName.contains("ResolverActivity", ignoreCase = true)
        if (!isChooser) return intent to pkg

        val concreteHandlers = queryIntentActivitiesSafe(intent)
            .mapNotNull { info ->
                val p = info.activityInfo?.packageName ?: return@mapNotNull null
                val n = info.activityInfo?.name.orEmpty()
                if (p == "android" || n.contains("ResolverActivity", ignoreCase = true)) return@mapNotNull null
                val label = runCatching { info.loadLabel(context.packageManager)?.toString() }.getOrNull().orEmpty().trim()
                p to label
            }
            .distinctBy { it.first }

        if (concreteHandlers.isEmpty()) return intent to pkg

        val pickedPkg = when {
            !appHint.isNullOrBlank() && !appHint.equals("music", ignoreCase = true) ->
                findBestAppMatch(appHint, concreteHandlers)?.first
            else -> null
        } ?: concreteHandlers.firstOrNull { (p, _) -> p in PREFERRED_MUSIC_PACKAGES }?.first
            ?: concreteHandlers.firstOrNull { (p, lbl) ->
                p.contains("music", ignoreCase = true) || lbl.contains("music", ignoreCase = true)
            }?.first
            ?: concreteHandlers.first().first

        val boundIntent = Intent(intent).setPackage(pickedPkg)
        JarvisLog.d("ACTION_CHOSEN", "Bypassed Android System chooser -> bound directly to package=$pickedPkg")
        return boundIntent to pickedPkg
    }

    private fun needsPostLaunchPlayAutomation(desc: String, resolvedPkg: String?): Boolean {
        val pkg = resolvedPkg.orEmpty().lowercase(Locale.US)
        if (desc.startsWith("DIRECT_LAUNCH") || desc.startsWith("DEEP_LINK") || desc.startsWith("YOUTUBE_SEARCH")) {
            return true
        }
        // YouTube, RVX Music, ReVanced Music, and YouTube Music frequently open Home or Search Results without auto-playing!
        return pkg == PKG_YOUTUBE ||
            pkg.contains("rvx") ||
            pkg.contains("revanced") ||
            pkg.contains("youtube.music")
    }

    private fun executePlayMusic(cmd: DeviceCommand.PlayMusic): DeviceCommandResult {
        val label = if (!cmd.artist.isNullOrBlank()) "\"${cmd.song}\" by ${cmd.artist}" else "\"${cmd.song}\""
        val candidates = buildPlayMusicIntents(cmd)

        for ((desc, rawIntent) in candidates) {
            val resolved = resolveActivitySafe(rawIntent)
            val initialPkg = resolved?.activityInfo?.packageName
            JarvisLog.d(
                "ACTION_CHOSEN",
                "PlayMusic candidate=$desc action=${rawIntent.action} data=${rawIntent.data} resolved=${resolved != null} targetPkg=$initialPkg"
            )
            if (resolved == null) continue

            val (intent, resolvedPkg) = bindConcreteTargetIfChooser(rawIntent, resolved, cmd.appHint)
            try {
                context.startActivity(intent)
                val appLabel = resolvedPkg?.let { resolveAppLabel(it) } ?: resolvedPkg ?: "Music"
                val openedViaSearch = desc.startsWith("MEDIA_PLAY_FROM_SEARCH") ||
                    desc.startsWith("YOUTUBE_SEARCH") ||
                    desc.startsWith("DEEP_LINK")
                val needsPlayTap = needsPostLaunchPlayAutomation(desc, resolvedPkg)
                val msg = if (desc.startsWith("MEDIA_PLAY_FROM_SEARCH") && !needsPlayTap) {
                    "Playing $label on $appLabel."
                } else {
                    "Opening $label in $appLabel."
                }
                JarvisLog.d(
                    "ACTION_RESULT",
                    "PlayMusic launched via $desc -> pkg=$resolvedPkg ($appLabel) openedViaSearch=$openedViaSearch needsPlayTap=$needsPlayTap"
                )
                return DeviceCommandResult(
                    executed = true,
                    displayMessage = msg,
                    spokenMessage = msg,
                    launchedPackage = resolvedPkg,
                    launchedAppLabel = appLabel,
                    openedViaSearchIntent = openedViaSearch,
                    needsPostLaunchPlayAutomation = needsPlayTap
                )
            } catch (t: Throwable) {
                JarvisLog.e("ACTION_RESULT", "PlayMusic candidate=$desc failed to startActivity", t)
            }
        }

        val errMsg = "I heard \"play $label\" but couldn't start music playback because no installed music app or browser resolved the media intent."
        JarvisLog.e("ACTION_RESULT", errMsg)
        return DeviceCommandResult(executed = false, displayMessage = errMsg, spokenMessage = errMsg)
    }

    private fun executeDialCall(cmd: DeviceCommand.DialCall): DeviceCommandResult {
        return if (cmd.isPhoneNumber) {
            val digits = cmd.target.replace(Regex("[^+0-9*#]"), "")
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            JarvisLog.d("ACTION_CHOSEN", "Firing ACTION_DIAL uri=tel:$digits")
            try {
                context.startActivity(dialIntent)
                val msg = "Opening phone dialer for ${cmd.target}."
                DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
            } catch (t: Throwable) {
                JarvisLog.e("ACTION_RESULT", "ACTION_DIAL failed for ${cmd.target}", t)
                val msg = "I heard \"call ${cmd.target}\" but couldn't open the dialer because ${t.message ?: t.javaClass.simpleName}."
                DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
            }
        } else {
            val contactSearch = Intent(Intent.ACTION_DIAL).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            JarvisLog.d("ACTION_CHOSEN", "Firing ACTION_DIAL for contact name=\"${cmd.target}\"")
            try {
                context.startActivity(contactSearch)
                val msg = "Opening Phone app so you can call ${cmd.target}."
                DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
            } catch (t: Throwable) {
                JarvisLog.e("ACTION_RESULT", "Opening Phone app failed for ${cmd.target}", t)
                val msg = "I heard \"call ${cmd.target}\" but couldn't open the Phone app because ${t.message ?: t.javaClass.simpleName}."
                DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
            }
        }
    }

    fun resolveInstalledApp(rawQuery: String): Pair<String, String>? {
        val pm = context.packageManager
        val cleanQuery = rawQuery.trim()
        if (cleanQuery.isBlank()) return null

        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        }.getOrDefault(emptyList())

        val candidates = installed.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(pm)?.toString() }.getOrNull().orEmpty().trim()
            if (label.isBlank()) null else (pkg to label)
        }.distinctBy { it.first }

        val knownPkg = KNOWN_APP_PACKAGES[cleanQuery.lowercase(Locale.US)]
        if (knownPkg != null && (pm.getLaunchIntentForPackage(knownPkg) != null || candidates.any { it.first == knownPkg })) {
            val niceName = candidates.firstOrNull { it.first == knownPkg }?.second
                ?: resolveAppLabel(knownPkg)
                ?: cleanQuery.replaceFirstChar { it.uppercase(Locale.US) }
            return knownPkg to niceName
        }

        findBestAppMatch(cleanQuery, candidates)?.let { return it }
        return null
    }

    fun resolveAppLabel(packageName: String): String? = runCatching {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(appInfo)?.toString()?.trim()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun launchAppPackage(packageName: String): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: return false
        return runCatching { context.startActivity(launchIntent) }.isSuccess
    }

    private fun executeOpenApp(rawQuery: String): DeviceCommandResult {
        val cleanQuery = rawQuery.trim()
        val bestMatch = resolveInstalledApp(cleanQuery)
        if (bestMatch != null && launchAppPackage(bestMatch.first)) {
            val msg = "Opening ${bestMatch.second}."
            return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        }

        val notFound = "I couldn't find an installed app named \"$cleanQuery\" on your device."
        return DeviceCommandResult(executed = false, displayMessage = notFound, spokenMessage = notFound)
    }

    private fun executeYouTubeSearch(query: String): DeviceCommandResult {
        val cleaned = query.trim()
        val encoded = URLEncoder.encode(cleaned, "UTF-8")
        val ytAppIntent = Intent(Intent.ACTION_SEARCH).apply {
            setPackage("com.google.android.youtube")
            putExtra("query", cleaned)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launchedApp = runCatching { context.startActivity(ytAppIntent) }.isSuccess

        val launched = launchedApp || runCatching {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=$encoded")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(webIntent)
        }.isSuccess

        return if (launched) {
            val msg = "Searching \"$cleaned\" on YouTube."
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else {
            val msg = "Unable to open YouTube search on this device."
            DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }
    }

    private fun executeGoogleSearch(query: String): DeviceCommandResult {
        val cleaned = query.trim()
        val encoded = URLEncoder.encode(cleaned, "UTF-8")
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://www.google.com/search?q=$encoded")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        return if (runCatching { context.startActivity(intent) }.isSuccess) {
            val msg = "Searching \"$cleaned\" on Google."
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else {
            val msg = "No browser app was found to search Google."
            DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }
    }

    private fun executeSpotifySearch(query: String): DeviceCommandResult {
        val cleaned = query.trim()
        val mediaIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage("com.spotify.music")
            putExtra(android.app.SearchManager.QUERY, cleaned)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching { context.startActivity(mediaIntent) }.isSuccess || runCatching {
            val uriIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://open.spotify.com/search/${URLEncoder.encode(cleaned, "UTF-8")}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(uriIntent)
        }.isSuccess

        return if (launched) {
            val msg = "Searching \"$cleaned\" on Spotify."
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else {
            val msg = "Unable to open Spotify search on this device."
            DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }
    }

    private fun executeMapsSearch(query: String): DeviceCommandResult {
        val cleaned = query.trim()
        val encoded = URLEncoder.encode(cleaned, "UTF-8")
        val geoIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("geo:0,0?q=$encoded")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val launched = runCatching { context.startActivity(geoIntent) }.isSuccess || runCatching {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.google.com/maps/search/?api=1&query=$encoded")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(webIntent)
        }.isSuccess

        return if (launched) {
            val msg = "Opening Maps for \"$cleaned\"."
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else {
            val msg = "Unable to open Maps on this device."
            DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }
    }

    private fun executeFlashlight(turnOn: Boolean): DeviceCommandResult {
        val hasCamera = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            val msg = "Camera permission is required for the flashlight. Grant Camera access in the JARVIS tab first."
            return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }

        val ok = runCatching {
            val camMgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val flashCameraId = camMgr.cameraIdList.firstOrNull { id ->
                val chars = camMgr.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return@runCatching false
            camMgr.setTorchMode(flashCameraId, turnOn)
            true
        }.getOrDefault(false)

        return if (ok) {
            val msg = if (turnOn) "Flashlight turned on." else "Flashlight turned off."
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else {
            val msg = "Unable to toggle the flashlight on this device."
            DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }
    }

    private fun executeSetTimer(seconds: Int, label: String?): DeviceCommandResult {
        val safeSec = seconds.coerceIn(1, 24 * 3600)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, safeSec)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (runCatching { context.startActivity(intent) }.isSuccess) {
            val pretty = formatDuration(safeSec)
            val msg = "Opening Clock to set a timer for $pretty."
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else {
            val msg = "No clock app was found to set a timer."
            DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }
    }

    private fun executeSetAlarm(hour24: Int, minute: Int, label: String?): DeviceCommandResult {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour24.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (runCatching { context.startActivity(intent) }.isSuccess) {
            val amPm = if (hour24 >= 12) "PM" else "AM"
            val h12 = when {
                hour24 == 0 -> 12
                hour24 > 12 -> hour24 - 12
                else -> hour24
            }
            val minStr = String.format(Locale.US, "%02d", minute)
            val msg = "Setting an alarm for $h12:$minStr $amPm."
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else {
            val msg = "No clock app was found to set an alarm."
            DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }
    }

    private fun executeMediaControl(action: MediaAction): DeviceCommandResult {
        val keyCode = when (action) {
            MediaAction.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            MediaAction.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            MediaAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        val ok = runCatching {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        }.getOrDefault(false)

        val msg = when (action) {
            MediaAction.PLAY -> "Playing media."
            MediaAction.PAUSE -> "Pausing media."
            MediaAction.NEXT -> "Skipping to next track."
            MediaAction.PREVIOUS -> "Going back to previous track."
        }
        return DeviceCommandResult(executed = ok, displayMessage = msg, spokenMessage = msg)
    }

    private fun executeSystemPanel(panel: SystemPanel): DeviceCommandResult {
        val intent = when (panel) {
            SystemPanel.WIFI -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            SystemPanel.BLUETOOTH -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            SystemPanel.SOUND -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_VOLUME)
            } else {
                Intent(Settings.ACTION_SOUND_SETTINGS)
            }
            SystemPanel.DISPLAY -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            SystemPanel.BATTERY -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
            SystemPanel.SETTINGS -> Intent(Settings.ACTION_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val ok = runCatching { context.startActivity(intent) }.isSuccess || runCatching {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        val msg = if (ok) "Opening ${panel.displayName}." else "Unable to open ${panel.displayName}."
        return DeviceCommandResult(executed = ok, displayMessage = msg, spokenMessage = msg)
    }

    private fun executeOpenCamera(): DeviceCommandResult {
        val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (runCatching { context.startActivity(intent) }.isSuccess) {
            val msg = "Opening Camera."
            DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
        } else {
            executeOpenApp("camera")
        }
    }

    companion object {
        const val PKG_SPOTIFY = "com.spotify.music"
        const val PKG_YOUTUBE_MUSIC = "com.google.android.apps.youtube.music"
        const val PKG_RVX_MUSIC = "app.rvx.android.apps.youtube.music"
        const val PKG_REVANCED_MUSIC = "app.revanced.android.apps.youtube.music"
        const val PKG_YOUTUBE = "com.google.android.youtube"
        const val PKG_APPLE_MUSIC = "com.apple.android.music"
        const val PKG_AMAZON_MUSIC = "com.amazon.mp3"
        const val PKG_SAMSUNG_MUSIC = "com.sec.android.app.music"

        private val PREFERRED_MUSIC_PACKAGES = setOf(
            PKG_SPOTIFY,
            PKG_RVX_MUSIC,
            PKG_REVANCED_MUSIC,
            PKG_YOUTUBE_MUSIC,
            PKG_APPLE_MUSIC,
            PKG_AMAZON_MUSIC,
            PKG_SAMSUNG_MUSIC
        )

        private val KNOWN_APP_PACKAGES = mapOf(
            "youtube" to "com.google.android.youtube",
            "yt" to "com.google.android.youtube",
            "chrome" to "com.android.chrome",
            "spotify" to "com.spotify.music",
            "whatsapp" to "com.whatsapp",
            "gmail" to "com.google.android.gm",
            "maps" to "com.google.android.apps.maps",
            "google maps" to "com.google.android.apps.maps",
            "instagram" to "com.instagram.android",
            "facebook" to "com.facebook.katana",
            "messenger" to "com.facebook.orca",
            "telegram" to "org.telegram.messenger",
            "tiktok" to "com.zhiliaoapp.musically",
            "play store" to "com.android.vending",
            "photos" to "com.google.android.apps.photos",
            "calculator" to "com.google.android.calculator",
            "calendar" to "com.google.android.calendar",
            "clock" to "com.google.android.deskclock",
            "notes" to "com.google.android.keep",
            "keep" to "com.google.android.keep",
            "keep notes" to "com.google.android.keep",
            "samsung notes" to "com.samsung.android.app.notes",
            "colornote" to "com.socialnmobile.dictapps.notepad.color.note",
            "settings" to "com.android.settings"
        )

        private val APP_ALIASES = mapOf(
            "yt" to "youtube",
            "you tube" to "youtube",
            "u tube" to "youtube",
            "whats app" to "whatsapp",
            "playstore" to "play store",
            "google chrome" to "chrome",
            "g mail" to "gmail",
            "insta" to "instagram",
            "fb" to "facebook",
            "tik tok" to "tiktok",
            "note" to "notes",
            "notepad" to "notes",
            "notes app" to "notes",
            "keep app" to "keep"
        )

        private val questionStartGuardRegex = Regex(
            "^(?:who|what|when|where|why|which|whose|whom|how|explain|describe|define|tell\\s+me\\s+about|summarize|compare|is|are|was|were|did|do|does|can\\s+you\\s+explain|could\\s+you\\s+explain|what's|who's|how's|why's)\\b",
            RegexOption.IGNORE_CASE
        )

        private val conversationalPrefixRegex = Regex(
            "^(?:(?:hey|ok|okay|hi)\\s+)?(?:jarvis[,]?\\s+)?(?:(?:can|could|would|will)\\s+you\\s+|i\\s+(?:want|need)\\s+(?:you\\s+)?to\\s+|i\\s+wanna\\s+|go\\s+ahead\\s+and\\s+|please\\s+)+",
            RegexOption.IGNORE_CASE
        )

        private val youtubeSearchRegex1 = Regex(
            "^(?:search|find|look\\s+up|watch|pull\\s+up|show\\s+me)\\s+(?:for\\s+)?(.+?)\\s+(?:on|in)\\s+(?:youtube|yt)\\b.*$",
            RegexOption.IGNORE_CASE
        )
        private val youtubeSearchRegex2 = Regex(
            "^(?:youtube|yt)\\s+(?:search|find)\\s+(?:for\\s+)?(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val youtubeSearchRegex3 = Regex(
            "^(?:open|go\\s+to)\\s+(?:youtube|yt)\\s+(?:and\\s+)?(?:search|find|watch)\\s+(?:for\\s+)?(.+)$",
            RegexOption.IGNORE_CASE
        )
        // Compound command: "open RVX Music and play Bruno Major song nothing" / "open Spotify and play Yellow by Coldplay"
        private val openAppAndPlayRegex = Regex(
            "^(?:open|launch|go\\s+to|in)\\s+(?:the\\s+)?([a-z0-9\\s]{2,32}?)(?:\\s+app)?(?:\\s*,?\\s*(?:and|then)\\s+|\\s+)(?:play|put\\s+on|listen\\s+to)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val genericPlayRegex = Regex(
            "^(?:play|put\\s+on|listen\\s+to)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        // Phrases after "in/on" that are part of song/artist names, NOT app names
        private val NON_APP_LOCATION_PHRASES = setOf(
            "the dark", "dark", "the rain", "rain", "the sky", "sky", "the sun", "sun",
            "the night", "night", "the morning", "morning", "a dream", "dream", "love",
            "my head", "my mind", "the wind", "fire", "the fire", "heaven", "hell",
            "the air", "the club", "the end", "time", "the water", "water", "sunshine",
            "the moon", "earth", "the floor", "the wall", "the road", "repeat", "loop",
            "shuffle", "the background", "background"
        )
        private val KNOWN_MEDIA_APP_CUES = setOf(
            "spotify", "youtube", "yt", "youtube music", "yt music", "rvx music",
            "revanced music", "rvx", "revanced", "apple music", "amazon music",
            "samsung music", "music", "music app", "soundcloud", "tidal", "deezer",
            "pandora", "vlc", "musicolet", "poweramp", "vimusic", "rimusic",
            "innertune", "newpipe", "music party", "audiomack", "bandcamp", "anghami"
        )
        private val googleSearchRegex1 = Regex(
            "^(?:search|look\\s+up|find)\\s+(?:for\\s+)?(.+?)\\s+(?:on|in)\\s+(?:google|the\\s+web|internet|browser)\\b.*$",
            RegexOption.IGNORE_CASE
        )
        private val googleSearchRegex2 = Regex(
            "^(?:google|search\\s+google\\s+for|search\\s+the\\s+web\\s+for|web\\s+search\\s+for)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val spotifySearchRegex = Regex(
            "^(?:search|find)\\s+(?:for\\s+)?(.+?)\\s+(?:on|in)\\s+spotify\\b.*$",
            RegexOption.IGNORE_CASE
        )
        private val callCommandRegex = Regex(
            "^(?:call|dial|phone|ring)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val mapsSearchRegex = Regex(
            "^(?:(?:search|find)\\s+(.+?)\\s+(?:on|in)\\s+(?:google\\s+)?maps|(?:navigate|directions|take\\s+me)\\s+to\\s+(.+))$",
            RegexOption.IGNORE_CASE
        )
        private val flashlightOnRegex = Regex(
            "(?:turn\\s+on|enable|switch\\s+on|open|activate)\\s+(?:the\\s+|my\\s+)?(?:flashlight|torch)|^(?:flashlight|torch)\\s+on$",
            RegexOption.IGNORE_CASE
        )
        private val flashlightOffRegex = Regex(
            "(?:turn\\s+off|disable|switch\\s+off|close|kill|stop)\\s+(?:the\\s+|my\\s+)?(?:flashlight|torch)|^(?:flashlight|torch)\\s+off$",
            RegexOption.IGNORE_CASE
        )
        private val openAppRegex = Regex(
            "^(?:open|launch|start|pull\\s+up|go\\s+to)\\s+(?:the\\s+|my\\s+)?(.+?)(?:\\s+app)?(?:\\s+for\\s+me)?$",
            RegexOption.IGNORE_CASE
        )

        private val alarmIntentCueRegex = Regex(
            "\\b(alarm|wake\\s+me|wake\\s+up)\\b",
            RegexOption.IGNORE_CASE
        )
        private val timerIntentCueRegex = Regex(
            "\\b(timer|countdown|count\\s+down|remind\\s+me\\s+in)\\b",
            RegexOption.IGNORE_CASE
        )
        private val timeExtractRegex = Regex(
            "(?:\\b(?:at|for|by|to)\\s+)?(\\d{1,2})(?::(\\d{2})|\\s+(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.|in\\s+the\\s+morning|tomorrow\\s+morning|this\\s+morning|morning|in\\s+the\\s+afternoon|afternoon|in\\s+the\\s+evening|evening|at\\s+night|tonight|night)?",
            RegexOption.IGNORE_CASE
        )
        private val durationUnitRegex = Regex(
            "(\\d+(?:\\.\\d+)?)\\s*(hours?|hrs?|hr|minutes?|mins?|min|seconds?|secs?|sec)\\b",
            RegexOption.IGNORE_CASE
        )
        private val actionTagRegex = Regex(
            "\\[\\[ACTION:([A-Z_]+)(?:\\|([^\\]]*))?]]|\\[ACTION:([A-Z_]+)(?:\\|([^\\]]*))?]",
            RegexOption.IGNORE_CASE
        )
        private val anyStrayActionTagRegex = Regex(
            "\\[\\[ACTION:[^\\]]*]]|\\[ACTION:[^\\]]*]|(?:^|[\\s,;])ACTION:[A-Z_]+(?:\\|[^\\s,\\]]*)?",
            RegexOption.IGNORE_CASE
        )

        // Cross-app UI automation regexes:
        // e.g. "find in notes app the title \"steam app\" and open it"
        private val appFindAndOpenRegex1 = Regex(
            "^(?:find|search|look\\s+up|locate)\\s+(?:for\\s+)?in\\s+(?:the\\s+)?([a-z0-9\\s]{2,28}?)\\s+(?:app\\s+)?(.+?)\\s+(?:and|then)\\s+(?:open|tap|click|select)\\s+(?:it|that|this|the\\s+(?:note|item|file|result))?$",
            RegexOption.IGNORE_CASE
        )
        // e.g. "in notes app find the title steam app and open it" / "in whatsapp search mom and open it"
        private val appFindAndOpenRegex2 = Regex(
            "^(?:open\\s+|go\\s+to\\s+|in\\s+)(?:the\\s+)?([a-z0-9\\s]{2,28}?)(?:\\s+app)?(?:\\s*,?\\s*and\\s+|\\s+)(?:find|search|look\\s+up|locate)\\s+(?:for\\s+)?(.+?)\\s*(?:(?:and|then)\\s+(?:open|tap|click|select)\\s+(?:it|that|this))?$",
            RegexOption.IGNORE_CASE
        )
        // e.g. "find steam app in notes and open it" / "search for invoice in gmail and open it"
        private val appFindAndOpenRegex3 = Regex(
            "^(?:find|search|look\\s+up)\\s+(?:for\\s+)?(.+?)\\s+(?:in|inside)\\s+(?:the\\s+)?([a-z0-9\\s]{2,28}?)(?:\\s+app)?(?:\\s+(?:and|then)\\s+(?:open|tap|click|select)\\s+(?:it|that|this))?$",
            RegexOption.IGNORE_CASE
        )
        // e.g. "open settings and tap battery" / "in spotify click library"
        private val appTapElementRegex = Regex(
            "^(?:(?:open|go\\s+to|in)\\s+(?:the\\s+)?([a-z0-9\\s]{2,28}?)(?:\\s+app)?(?:\\s*,?\\s*and\\s+|\\s+))?(?:tap|click|press|select)\\s+(?:on\\s+)?(?:the\\s+)?(.+?)(?:\\s+button|\\s+tab|\\s+icon)?$",
            RegexOption.IGNORE_CASE
        )
        // e.g. "open notes and write buy milk" / "in notes create a note saying buy milk" / "take a note buy milk"
        private val appCreateNoteRegex = Regex(
            "^(?:(?:open|go\\s+to|in)\\s+(?:the\\s+)?([a-z0-9\\s]{2,28}?)(?:\\s+app)?(?:\\s*,?\\s*and\\s+|\\s+))?(?:create|make|add|write|take)\\s+(?:a\\s+)?(?:new\\s+)?note\\s+(?:saying\\s+|that\\s+says\\s+|titled\\s+)?(.+)$",
            RegexOption.IGNORE_CASE
        )
        // e.g. "in discord type hello everyone"
        private val appTypeTextRegex = Regex(
            "^(?:(?:open|go\\s+to|in)\\s+(?:the\\s+)?([a-z0-9\\s]{2,28}?)(?:\\s+app)?(?:\\s*,?\\s*and\\s+|\\s+))(?:type|write|enter)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )

        /**
         * Layer 1 Natural-Language Command Parser.
         * Normalizes spoken numbers, times, and phonetic slips BEFORE matching human intents.
         * Returns null for normal questions so JARVIS answers them with AI normally.
         */
        fun parseCommand(rawSpoken: String): DeviceCommand? {
            val normalized = SpokenTextNormalizer.normalize(rawSpoken)
                .replace(Regex("[.!?]+$"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (normalized.length < 3) return null

            val stripped = normalized.replace(conversationalPrefixRegex, "").trim()
            val text = stripped.ifBlank { normalized }
            val lower = text.lowercase(Locale.US)

            if (questionStartGuardRegex.containsMatchIn(lower)) {
                return null
            }

            // 1. Music & video playback:
            //    - Compound: "open RVX Music and play Bruno Major song nothing"
            //    - Direct:   "play nothing by Bruno Major in RVX Music", "play nothing by Bruno Major on YouTube"
            openAppAndPlayRegex.matchEntire(text)?.let { m ->
                val rawApp = m.groupValues[1].trim()
                val playPayload = m.groupValues[2].trim()
                parsePlayMusicPayload(playPayload, explicitAppHint = rawApp)?.let { return it }
            }
            if (lower !in setOf("play music", "play the music")) {
                genericPlayRegex.matchEntire(text)?.let { m ->
                    val playPayload = m.groupValues[1].trim()
                    val payloadLower = playPayload.lowercase(Locale.US)
                    if (!payloadLower.startsWith("a game") && !payloadLower.contains("with me")) {
                        parsePlayMusicPayload(playPayload, explicitAppHint = null)?.let { return it }
                    }
                }
            }

            youtubeSearchRegex1.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
                return DeviceCommand.SearchYouTube(it)
            }
            youtubeSearchRegex2.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
                return DeviceCommand.SearchYouTube(it)
            }
            youtubeSearchRegex3.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
                return DeviceCommand.SearchYouTube(it)
            }
            spotifySearchRegex.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
                return DeviceCommand.SearchSpotify(it)
            }
            mapsSearchRegex.matchEntire(text)?.let { m ->
                val target = m.groupValues.getOrNull(1).orEmpty().ifBlank { m.groupValues.getOrNull(2).orEmpty() }.trim()
                if (target.isNotBlank() && !isAppNameOnly(target)) return DeviceCommand.SearchMaps(target)
            }
            googleSearchRegex1.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
                return DeviceCommand.SearchGoogle(it)
            }
            googleSearchRegex2.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
                return DeviceCommand.SearchGoogle(it)
            }

            // 1b. Call / Dial ("call 911", "call 555-1234", "call Mom")
            callCommandRegex.matchEntire(text)?.let { m ->
                val target = m.groupValues[1].trim()
                val wordCount = target.split(Regex("\\s+")).size
                val looksLikePhone = Regex("^[+0-9()\\-\\s*#]{3,20}$").matches(target) && target.any { it.isDigit() }
                if (target.isNotBlank() && (looksLikePhone || wordCount <= 3)) {
                    return DeviceCommand.DialCall(target = target, isPhoneNumber = looksLikePhone)
                }
            }

            // 2. Flashlight
            if (flashlightOnRegex.containsMatchIn(lower)) return DeviceCommand.Flashlight(turnOn = true)
            if (flashlightOffRegex.containsMatchIn(lower)) return DeviceCommand.Flashlight(turnOn = false)

            // 3. Natural Alarm & Timer parsing
            if (alarmIntentCueRegex.containsMatchIn(lower)) {
                extractAlarmTime(text)?.let { (h24, min) ->
                    return DeviceCommand.SetAlarm(h24, min, null)
                }
            }
            if (timerIntentCueRegex.containsMatchIn(lower)) {
                extractTimerSeconds(text)?.let { secs ->
                    return DeviceCommand.SetTimer(secs, null)
                }
            }

            // 4. Media controls
            when {
                lower in setOf("pause music", "pause media", "pause song", "stop music", "pause the music", "stop the music", "pause the song") ->
                    return DeviceCommand.MediaControl(MediaAction.PAUSE)
                lower in setOf("play music", "resume music", "resume media", "continue music", "play the music", "resume the music") ->
                    return DeviceCommand.MediaControl(MediaAction.PLAY)
                lower in setOf("next song", "next track", "skip song", "skip track", "skip this song", "next music") ->
                    return DeviceCommand.MediaControl(MediaAction.NEXT)
                lower in setOf("previous song", "previous track", "last song", "go back track", "previous music") ->
                    return DeviceCommand.MediaControl(MediaAction.PREVIOUS)
            }

            // 5. System quick panels & settings
            when {
                lower.contains("wi-fi") || lower.contains("wifi") -> {
                    if (lower.startsWith("open ") || lower.startsWith("turn ") || lower.startsWith("toggle ") || lower.startsWith("show ") || lower.startsWith("check ")) {
                        return DeviceCommand.OpenSystemPanel(SystemPanel.WIFI)
                    }
                }
                lower.contains("bluetooth") -> {
                    if (lower.startsWith("open ") || lower.startsWith("turn ") || lower.startsWith("toggle ") || lower.startsWith("show ") || lower.startsWith("check ")) {
                        return DeviceCommand.OpenSystemPanel(SystemPanel.BLUETOOTH)
                    }
                }
                lower in setOf("open sound settings", "open volume settings", "volume settings", "sound settings") ->
                    return DeviceCommand.OpenSystemPanel(SystemPanel.SOUND)
                lower in setOf("open display settings", "open brightness settings", "display settings", "brightness settings") ->
                    return DeviceCommand.OpenSystemPanel(SystemPanel.DISPLAY)
                lower in setOf("open battery settings", "battery settings") ->
                    return DeviceCommand.OpenSystemPanel(SystemPanel.BATTERY)
                lower in setOf("open settings", "launch settings", "open device settings", "settings") ->
                    return DeviceCommand.OpenSystemPanel(SystemPanel.SETTINGS)
                lower in setOf("open camera", "launch camera", "take a photo", "take a picture") ->
                    return DeviceCommand.OpenCamera
            }

            // 6. Cross-App UI Automation Commands (before generic "open <app>"!)
            parseCrossAppTask(text, lower)?.let { return it }

            // 7. Generic "open <app>" / "launch <app>" / "go to <app>"
            openAppRegex.matchEntire(text)?.let { m ->
                val rawApp = m.groupValues[1].trim()
                val wordCount = rawApp.split(Regex("\\s+")).size
                if (rawApp.isNotBlank() && wordCount <= 4 && !rawApp.contains("?")) {
                    val lowerApp = rawApp.lowercase(Locale.US)
                    val normalizedApp = APP_ALIASES[lowerApp] ?: lowerApp
                    return DeviceCommand.OpenApp(normalizedApp)
                }
            }

            return null
        }

        /**
         * Parses any play payload into a structured [DeviceCommand.PlayMusic]:
         * - "nothing by Bruno Major in RVX Music" -> song="nothing", artist="Bruno Major", appHint="rvx music"
         * - "Bruno Major song nothing" -> song="nothing", artist="Bruno Major"
         * - "Blinding Lights by The Weeknd" -> song="Blinding Lights", artist="The Weeknd"
         * - "Dancing in the Dark by Bruce Springsteen" -> keeps "in the Dark" inside song!
         */
        private fun parsePlayMusicPayload(
            rawPayload: String,
            explicitAppHint: String?
        ): DeviceCommand.PlayMusic? {
            var body = rawPayload.trim()
                .replace(Regex("^(?:the\\s+song\\s+|song\\s+|track\\s+|music\\s+|video\\s+)", RegexOption.IGNORE_CASE), "")
                .trim()
            if (body.isBlank()) return null

            var appHint = normalizeMusicAppHint(explicitAppHint)

            // 1. Extract trailing "in/on <app>" if no explicit app hint was given upfront
            if (appHint == null) {
                val trailingAppRegex = Regex(
                    "^(.+?)\\s+(?:on|in|using|via)\\s+(?:the\\s+)?([a-z0-9][a-z0-9\\s._-]{1,28}?)(?:\\s+app)?$",
                    RegexOption.IGNORE_CASE
                )
                trailingAppRegex.matchEntire(body)?.let { m ->
                    val before = m.groupValues[1].trim()
                    val candidateApp = m.groupValues[2].trim()
                    val candLower = candidateApp.lowercase(Locale.US)
                    val candWords = candLower.split(Regex("\\s+"))
                    val isExplicitMediaApp = candLower in KNOWN_MEDIA_APP_CUES ||
                        candLower.endsWith(" music") ||
                        candLower.endsWith(" player") ||
                        candLower.contains("youtube") ||
                        candLower.contains("spotify") ||
                        candLower.contains("rvx") ||
                        candLower.contains("revanced") ||
                        rawPayload.lowercase(Locale.US).endsWith(" app")
                    // Also allow short app names after "by <artist> in/on <app>" as long as not a lyric location
                    val hasByClauseBefore = Regex("\\s+by\\s+", RegexOption.IGNORE_CASE).containsMatchIn(before)
                    val looksLikeAppAfterArtist = hasByClauseBefore &&
                        candWords.size in 1..3 &&
                        candLower !in NON_APP_LOCATION_PHRASES &&
                        !candLower.startsWith("the ")
                    if (before.isNotBlank() && (isExplicitMediaApp || looksLikeAppAfterArtist)) {
                        body = before
                        appHint = normalizeMusicAppHint(candidateApp)
                    }
                }
            }

            // 2. Parse "<song> by <artist>"
            Regex("^(.+?)\\s+by\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(body)?.let { m ->
                val song = m.groupValues[1].trim().trim('"', '\'')
                val artist = m.groupValues[2].trim().trim('"', '\'')
                if (song.isNotBlank() && artist.isNotBlank()) {
                    return DeviceCommand.PlayMusic(song = song, artist = artist, appHint = appHint)
                }
            }

            // 3. Parse "<artist> song <song>" / "<artist>'s song <song>" (e.g. "Bruno Major song nothing")
            Regex("^(.+?)(?:'s|’s)?\\s+(?:song|track|single)\\s+(?:called\\s+|titled\\s+|named\\s+)?(.+)$", RegexOption.IGNORE_CASE)
                .matchEntire(body)?.let { m ->
                    val artist = m.groupValues[1].trim().trim('"', '\'')
                    val song = m.groupValues[2].trim().trim('"', '\'')
                    if (song.isNotBlank() && artist.isNotBlank()) {
                        return DeviceCommand.PlayMusic(song = song, artist = artist, appHint = appHint)
                    }
                }

            // 4. Plain song/video title (guard against long conversational sentences when no app hint was given)
            val cleanSong = body.trim().trim('"', '\'')
            val wordCount = cleanSong.split(Regex("\\s+")).size
            if (cleanSong.isBlank() || (appHint == null && wordCount > 8)) return null
            return DeviceCommand.PlayMusic(song = cleanSong, artist = null, appHint = appHint)
        }

        private fun normalizeMusicAppHint(rawHint: String?): String? {
            if (rawHint.isNullOrBlank()) return null
            val cleaned = rawHint.trim()
                .lowercase(Locale.US)
                .removeSuffix(" app")
                .removeSuffix(" application")
                .trim()
            return when (cleaned) {
                "spotify" -> "spotify"
                "youtube music", "yt music" -> "youtube music"
                "rvx music", "rvx" -> "rvx music"
                "revanced music" -> "revanced music"
                "youtube", "yt", "you tube", "u tube" -> "youtube"
                "apple music" -> "apple music"
                "amazon music" -> "amazon music"
                "music", "music app" -> "music"
                else -> APP_ALIASES[cleaned] ?: cleaned
            }
        }

        private fun parseCrossAppTask(text: String, lower: String): DeviceCommand.AppTask? {
            if (lower in setOf("scroll down", "swipe down", "page down")) {
                return DeviceCommand.AppTask(null, listOf(AppStep.Scroll(forward = true)))
            }
            if (lower in setOf("scroll up", "swipe up", "page up")) {
                return DeviceCommand.AppTask(null, listOf(AppStep.Scroll(forward = false)))
            }
            if (lower in setOf("go back", "navigate back", "press back")) {
                return DeviceCommand.AppTask(null, listOf(AppStep.GoBack))
            }

            appCreateNoteRegex.matchEntire(text)?.let { m ->
                val appRaw = cleanAppNameArg(m.groupValues[1])?.ifBlank { "notes" } ?: "notes"
                val content = cleanTargetQuery(m.groupValues[2])
                if (content.isNotBlank()) {
                    return DeviceCommand.AppTask(appRaw, listOf(AppStep.CreateNote(content)))
                }
            }

            appFindAndOpenRegex1.matchEntire(text)?.let { m ->
                val app = cleanAppNameArg(m.groupValues[1])
                val target = cleanTargetQuery(m.groupValues[2])
                if (!app.isNullOrBlank() && target.isNotBlank()) {
                    return DeviceCommand.AppTask(app, listOf(AppStep.SearchAndOpen(target)))
                }
            }

            appFindAndOpenRegex2.matchEntire(text)?.let { m ->
                val app = cleanAppNameArg(m.groupValues[1])
                val target = cleanTargetQuery(m.groupValues[2])
                val wantsOpen = Regex("\\b(?:and|then)\\s+(?:open|tap|click|select)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) ||
                    Regex("\\bfind\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
                if (!app.isNullOrBlank() && target.isNotBlank()) {
                    val step = if (wantsOpen) AppStep.SearchAndOpen(target) else AppStep.SearchInApp(target)
                    return DeviceCommand.AppTask(app, listOf(step))
                }
            }

            appFindAndOpenRegex3.matchEntire(text)?.let { m ->
                val target = cleanTargetQuery(m.groupValues[1])
                val app = cleanAppNameArg(m.groupValues[2])
                val wantsOpen = Regex("\\b(?:and|then)\\s+(?:open|tap|click|select)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) ||
                    Regex("^find\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
                if (!app.isNullOrBlank() && target.isNotBlank()) {
                    val step = if (wantsOpen) AppStep.SearchAndOpen(target) else AppStep.SearchInApp(target)
                    return DeviceCommand.AppTask(app, listOf(step))
                }
            }

            appTapElementRegex.matchEntire(text)?.let { m ->
                val app = cleanAppNameArg(m.groupValues[1])
                val target = cleanTargetQuery(m.groupValues[2])
                if (target.isNotBlank()) {
                    return DeviceCommand.AppTask(app, listOf(AppStep.FindAndTap(target)))
                }
            }

            appTypeTextRegex.matchEntire(text)?.let { m ->
                val app = cleanAppNameArg(m.groupValues[1])
                val content = cleanTargetQuery(m.groupValues[2])
                if (content.isNotBlank()) {
                    return DeviceCommand.AppTask(app, listOf(AppStep.TypeText(content)))
                }
            }

            return null
        }

        private fun cleanAppNameArg(raw: String?): String? {
            val cleaned = raw.orEmpty()
                .trim()
                .removeSuffix(" app")
                .removeSuffix(" application")
                .trim()
            if (cleaned.isEmpty()) return null
            val lower = cleaned.lowercase(Locale.US)
            return APP_ALIASES[lower] ?: lower
        }

        private fun cleanTargetQuery(raw: String): String {
            var q = raw.trim()
            q = q.replace(Regex("^(?:the\\s+)?(?:title|name|note|item|file|contact|page)\\s+(?:called|named|titled)?\\s*", RegexOption.IGNORE_CASE), "")
            q = q.replace(Regex("^(?:called|named|titled)\\s+", RegexOption.IGNORE_CASE), "")
            q = q.trim().trim('"', '\'', '“', '”', '‘', '’').trim()
            return q
        }

        /**
         * Layer 2 Semantic LLM Action Tag parser.
         * Allows the local LLM (Qwen 2.5) to translate indirect/creative human requests
         * into a verified device command when summoned with Device Control enabled.
         */
        fun parseLlmActionTag(llmResponse: String): DeviceCommand? {
            val match = actionTagRegex.find(llmResponse) ?: return null
            val action = match.groupValues[1].ifBlank { match.groupValues[3] }.uppercase(Locale.US)
            val arg = match.groupValues[2].ifBlank { match.groupValues[4] }.trim()

            return when (action) {
                "OPEN_APP" -> arg.takeIf { it.isNotBlank() }?.let { DeviceCommand.OpenApp(it) }
                "YOUTUBE_SEARCH" -> arg.takeIf { it.isNotBlank() }?.let { DeviceCommand.SearchYouTube(it) }
                "GOOGLE_SEARCH" -> arg.takeIf { it.isNotBlank() }?.let { DeviceCommand.SearchGoogle(it) }
                "SPOTIFY_SEARCH" -> arg.takeIf { it.isNotBlank() }?.let { DeviceCommand.SearchSpotify(it) }
                "MAPS_SEARCH" -> arg.takeIf { it.isNotBlank() }?.let { DeviceCommand.SearchMaps(it) }
                "FLASHLIGHT" -> when (arg.uppercase(Locale.US)) {
                    "ON", "TRUE" -> DeviceCommand.Flashlight(true)
                    "OFF", "FALSE" -> DeviceCommand.Flashlight(false)
                    else -> null
                }
                "SET_ALARM" -> {
                    val parts = arg.split(":")
                    val h = parts.getOrNull(0)?.trim()?.toIntOrNull()
                    val m = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                    if (h != null && h in 0..23 && m in 0..59) DeviceCommand.SetAlarm(h, m, null) else null
                }
                "SET_TIMER" -> {
                    val secs = arg.toIntOrNull()
                    if (secs != null && secs in 1..86400) DeviceCommand.SetTimer(secs, null) else null
                }
                "MEDIA" -> when (arg.uppercase(Locale.US)) {
                    "PLAY" -> DeviceCommand.MediaControl(MediaAction.PLAY)
                    "PAUSE" -> DeviceCommand.MediaControl(MediaAction.PAUSE)
                    "NEXT" -> DeviceCommand.MediaControl(MediaAction.NEXT)
                    "PREVIOUS" -> DeviceCommand.MediaControl(MediaAction.PREVIOUS)
                    else -> null
                }
                "SETTINGS" -> when (arg.uppercase(Locale.US)) {
                    "WIFI" -> DeviceCommand.OpenSystemPanel(SystemPanel.WIFI)
                    "BLUETOOTH" -> DeviceCommand.OpenSystemPanel(SystemPanel.BLUETOOTH)
                    "SOUND" -> DeviceCommand.OpenSystemPanel(SystemPanel.SOUND)
                    "DISPLAY" -> DeviceCommand.OpenSystemPanel(SystemPanel.DISPLAY)
                    "BATTERY" -> DeviceCommand.OpenSystemPanel(SystemPanel.BATTERY)
                    else -> DeviceCommand.OpenSystemPanel(SystemPanel.SETTINGS)
                }
                "CAMERA" -> DeviceCommand.OpenCamera
                else -> null
            }
        }

        fun parseStructuredClassifierLine(raw: String): DeviceCommand? {
            val firstLine = raw.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() } ?: return null
            if (firstLine.equals("NONE", ignoreCase = true)) return null
            val parts = firstLine.split("|").map { it.trim() }
            val action = parts.firstOrNull()?.uppercase(Locale.US) ?: return null
            val arg1 = parts.getOrNull(1).orEmpty()
            val arg2 = parts.getOrNull(2).orEmpty()
            return when (action) {
                "APP_FIND_OPEN" -> if (arg1.isNotBlank() && arg2.isNotBlank()) {
                    DeviceCommand.AppTask(cleanAppNameArg(arg1), listOf(AppStep.SearchAndOpen(cleanTargetQuery(arg2))))
                } else null
                "CAMERA" -> DeviceCommand.OpenCamera
                else -> parseLlmActionTag("[[ACTION:$action|$arg1]]")
            }
        }

        fun containsOnlyActionGarbage(text: String): Boolean {
            val stripped = stripActionTags(text)
            return stripped.isBlank()
        }

        fun stripActionTags(text: String): String {
            if (!text.contains("ACTION:", ignoreCase = true)) return text.trim()
            return text
                .replace(anyStrayActionTagRegex, "")
                .replace(Regex("[ \\t]*[,;]+[ \\t]*(?=\\n|$)"), "")
                .replace(Regex("^[ \\t]*[,;]+[ \\t]*", RegexOption.MULTILINE), "")
                .replace(Regex("[ \\t]{2,}"), " ")
                .replace(Regex("\\n{3,}"), "\n\n")
                .trim()
                .trim(',', ';')
                .trim()
        }

        private fun isAppNameOnly(target: String): Boolean {
            val lower = target.lowercase(Locale.US)
            return lower in KNOWN_APP_PACKAGES || lower in APP_ALIASES
        }

        internal fun extractAlarmTime(normalizedText: String): Pair<Int, Int>? {
            val lower = normalizedText.lowercase(Locale.US)
            val m = timeExtractRegex.find(lower) ?: return null
            var hour = m.groupValues[1].toIntOrNull() ?: return null
            val minRaw = m.groupValues[2].ifBlank { m.groupValues[3] }
            val minute = minRaw.toIntOrNull() ?: 0
            val periodCue = (m.groupValues[4].ifBlank { lower }).lowercase(Locale.US).replace(".", "")

            val isPm = periodCue.contains("pm") ||
                periodCue.contains("afternoon") ||
                periodCue.contains("evening") ||
                periodCue.contains("night") ||
                periodCue.contains("tonight")
            val isAm = periodCue.contains("am") || periodCue.contains("morning")

            if (isPm && hour in 1..11) hour += 12
            if (isAm && hour == 12) hour = 0
            if (hour !in 0..23 || minute !in 0..59) return null
            return hour to minute
        }

        internal fun extractTimerSeconds(normalizedText: String): Int? {
            var totalSeconds = 0
            var matchedAny = false
            for (m in durationUnitRegex.findAll(normalizedText)) {
                val qty = m.groupValues[1].toDoubleOrNull() ?: continue
                val unit = m.groupValues[2].lowercase(Locale.US)
                val mult = when {
                    unit.startsWith("h") -> 3600.0
                    unit.startsWith("m") -> 60.0
                    else -> 1.0
                }
                totalSeconds += (qty * mult).toInt()
                matchedAny = true
            }
            // Also catch "half a minute" / "half an hour"
            val lower = normalizedText.lowercase(Locale.US)
            if (lower.contains("half a minute") || lower.contains("half minute")) {
                totalSeconds += 30
                matchedAny = true
            } else if (lower.contains("half an hour") || lower.contains("half hour")) {
                totalSeconds += 1800
                matchedAny = true
            }
            return if (matchedAny && totalSeconds > 0) totalSeconds else null
        }

        fun findBestAppMatch(
            appQuery: String,
            installedApps: List<Pair<String, String>>
        ): Pair<String, String>? {
            val rawLower = appQuery.trim().lowercase(Locale.US)
            val query = APP_ALIASES[rawLower] ?: rawLower
            val compactQuery = query.replace(Regex("[^a-z0-9]"), "")
            if (compactQuery.isEmpty()) return null

            installedApps.firstOrNull { (_, label) ->
                label.trim().lowercase(Locale.US) == query ||
                    label.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "") == compactQuery
            }?.let { return it }

            val knownPkg = KNOWN_APP_PACKAGES[query]
            if (knownPkg != null) {
                installedApps.firstOrNull { it.first == knownPkg }?.let { return it }
            }

            installedApps.firstOrNull { (_, label) ->
                label.trim().lowercase(Locale.US).startsWith(query) ||
                    label.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "").startsWith(compactQuery)
            }?.let { return it }

            return installedApps
                .filter { (_, label) ->
                    val compactLabel = label.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
                    compactLabel.contains(compactQuery) || compactQuery.contains(compactLabel) && compactLabel.length >= 4
                }
                .minByOrNull { it.second.length }
        }

        private fun formatDuration(totalSeconds: Int): String {
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val secs = totalSeconds % 60
            return buildList {
                if (hours > 0) add("$hours ${if (hours == 1) "hour" else "hours"}")
                if (minutes > 0) add("$minutes ${if (minutes == 1) "minute" else "minutes"}")
                if (secs > 0 && hours == 0) add("$secs ${if (secs == 1) "second" else "seconds"}")
            }.joinToString(" ").ifBlank { "$totalSeconds seconds" }
        }
    }
}
