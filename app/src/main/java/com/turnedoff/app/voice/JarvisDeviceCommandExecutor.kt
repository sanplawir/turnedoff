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
    val spokenMessage: String
)

/**
 * Wake-gated, permission-checked Android device command parser & executor.
 *
 * Security & User-Control Guarantees:
 * - Only invoked from JarvisVoiceService AFTER the user explicitly summoned the JARVIS popup
 *   via "Jarvis Assemble" (never from passive background standby or unprompted LLM output).
 * - Strictly checks [deviceControlPermitted] (user's explicit Device Control toggle) before
 *   executing any app launch, search, or device action.
 */
class JarvisDeviceCommandExecutor(private val context: Context) {

    fun execute(command: DeviceCommand, deviceControlPermitted: Boolean): DeviceCommandResult {
        if (!deviceControlPermitted) {
            val msg = "Device Control is turned off. Enable \"Allow JARVIS Device Control\" in the JARVIS tab to let me open apps or control your device."
            return DeviceCommandResult(executed = false, displayMessage = msg, spokenMessage = msg)
        }

        return when (command) {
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
        }
    }

    private fun executeOpenApp(rawQuery: String): DeviceCommandResult {
        val pm = context.packageManager
        val cleanQuery = rawQuery.trim()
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

        val bestMatch = findBestAppMatch(cleanQuery, candidates)
        if (bestMatch != null) {
            val launchIntent = pm.getLaunchIntentForPackage(bestMatch.first)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (launchIntent != null && runCatching { context.startActivity(launchIntent) }.isSuccess) {
                val msg = "Opening ${bestMatch.second}."
                return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
            }
        }

        // Fallback to well-known package names directly if launcher query was filtered on OEM ROM
        val knownPkg = KNOWN_APP_PACKAGES[cleanQuery.lowercase(Locale.US)]
        if (knownPkg != null) {
            val launchIntent = pm.getLaunchIntentForPackage(knownPkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (launchIntent != null && runCatching { context.startActivity(launchIntent) }.isSuccess) {
                val niceName = cleanQuery.replaceFirstChar { it.uppercase(Locale.US) }
                val msg = "Opening $niceName."
                return DeviceCommandResult(executed = true, displayMessage = msg, spokenMessage = msg)
            }
        }

        val notFound = "I couldn't find an installed app named \"$cleanQuery\" on your device."
        return DeviceCommandResult(executed = false, displayMessage = notFound, spokenMessage = notFound)
    }

    private fun executeYouTubeSearch(query: String): DeviceCommandResult {
        val cleaned = query.trim()
        val encoded = URLEncoder.encode(cleaned, "UTF-8")
        // 1. Prefer native YouTube app search intent if YouTube is installed
        val ytAppIntent = Intent(Intent.ACTION_SEARCH).apply {
            setPackage("com.google.android.youtube")
            putExtra("query", cleaned)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launchedApp = runCatching { context.startActivity(ytAppIntent) }.isSuccess

        // 2. Fallback to HTTPS YouTube results URL (automatically handled by YouTube app or browser)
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
            val msg = "Setting a timer for $pretty."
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
            "clock" to "com.google.android.deskclock"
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
            "tik tok" to "tiktok"
        )

        private val SPOKEN_NUMBERS = mapOf(
            "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
            "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
            "eleven" to 11, "twelve" to 12, "fifteen" to 15, "twenty" to 20,
            "thirty" to 30, "forty" to 40, "forty five" to 45, "fifty" to 50, "sixty" to 60
        )

        private val youtubeSearchRegex1 = Regex(
            "^(?:please\\s+)?(?:search|find|look up|play|watch)\\s+(?:for\\s+)?(.+?)\\s+(?:on|in)\\s+(?:you\\s?tube|yt)\\b.*$",
            RegexOption.IGNORE_CASE
        )
        private val youtubeSearchRegex2 = Regex(
            "^(?:please\\s+)?(?:you\\s?tube|yt)\\s+(?:search|play|find)\\s+(?:for\\s+)?(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val youtubeSearchRegex3 = Regex(
            "^(?:please\\s+)?(?:open|go to)\\s+(?:you\\s?tube|yt)\\s+(?:and\\s+)?(?:search|play|find)\\s+(?:for\\s+)?(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val googleSearchRegex1 = Regex(
            "^(?:please\\s+)?(?:search|look up|find)\\s+(?:for\\s+)?(.+?)\\s+(?:on|in)\\s+(?:google|the web|internet|browser)\\b.*$",
            RegexOption.IGNORE_CASE
        )
        private val googleSearchRegex2 = Regex(
            "^(?:please\\s+)?google\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val spotifySearchRegex = Regex(
            "^(?:please\\s+)?(?:search|play|find)\\s+(?:for\\s+)?(.+?)\\s+(?:on|in)\\s+spotify\\b.*$",
            RegexOption.IGNORE_CASE
        )
        private val mapsSearchRegex = Regex(
            "^(?:please\\s+)?(?:(?:search|find)\\s+(.+?)\\s+(?:on|in)\\s+(?:google\\s+)?maps|(?:navigate|directions)\\s+to\\s+(.+))$",
            RegexOption.IGNORE_CASE
        )
        private val flashlightOnRegex = Regex(
            "^(?:please\\s+)?(?:turn\\s+on|enable|switch\\s+on)\\s+(?:the\\s+|my\\s+)?(?:flashlight|torch)|^(?:flashlight|torch)\\s+on$",
            RegexOption.IGNORE_CASE
        )
        private val flashlightOffRegex = Regex(
            "^(?:please\\s+)?(?:turn\\s+off|disable|switch\\s+off)\\s+(?:the\\s+|my\\s+)?(?:flashlight|torch)|^(?:flashlight|torch)\\s+off$",
            RegexOption.IGNORE_CASE
        )
        private val timerRegex = Regex(
            "^(?:please\\s+)?(?:set\\s+(?:a\\s+)?)?timer\\s+(?:for\\s+)?([a-z0-9]+)\\s*(second|seconds|sec|minute|minutes|min|hour|hours|hr|hrs)\\b.*$",
            RegexOption.IGNORE_CASE
        )
        private val alarmRegex = Regex(
            "^(?:please\\s+)?(?:set\\s+(?:an\\s+)?alarm|wake\\s+me\\s+up)\\s+(?:for|at)\\s+(\\d{1,2})(?::(\\d{2})|\\s+(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)?\\b.*$",
            RegexOption.IGNORE_CASE
        )
        private val openAppRegex = Regex(
            "^(?:please\\s+)?(?:open|launch|start)\\s+(?:the\\s+|my\\s+)?(.+?)(?:\\s+app)?$",
            RegexOption.IGNORE_CASE
        )

        /**
         * Parses an explicit user command spoken AFTER summoning JARVIS.
         * Returns null for normal questions so JARVIS answers them with AI normally.
         */
        fun parseCommand(rawSpoken: String): DeviceCommand? {
            val text = rawSpoken
                .replace(Regex("[.!?]+$"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (text.length < 3) return null
            val lower = text.lowercase(Locale.US)

            // 1. In-app search commands (check before generic "open <app>")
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
                if (target.isNotBlank()) return DeviceCommand.SearchMaps(target)
            }
            googleSearchRegex1.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
                return DeviceCommand.SearchGoogle(it)
            }
            googleSearchRegex2.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
                return DeviceCommand.SearchGoogle(it)
            }

            // 2. Flashlight
            if (flashlightOnRegex.containsMatchIn(lower)) return DeviceCommand.Flashlight(turnOn = true)
            if (flashlightOffRegex.containsMatchIn(lower)) return DeviceCommand.Flashlight(turnOn = false)

            // 3. Timer & Alarm
            timerRegex.matchEntire(text)?.let { m ->
                val rawNum = m.groupValues[1].lowercase(Locale.US)
                val unit = m.groupValues[2].lowercase(Locale.US)
                val amount = rawNum.toIntOrNull() ?: SPOKEN_NUMBERS[rawNum]
                if (amount != null && amount > 0) {
                    val mult = when {
                        unit.startsWith("h") -> 3600
                        unit.startsWith("m") -> 60
                        else -> 1
                    }
                    return DeviceCommand.SetTimer(amount * mult, null)
                }
            }
            alarmRegex.matchEntire(text)?.let { m ->
                var hour = m.groupValues[1].toIntOrNull() ?: return@let
                val min = m.groupValues[2].ifBlank { m.groupValues[3] }.toIntOrNull() ?: 0
                val meridiem = m.groupValues[4].lowercase(Locale.US).replace(".", "")
                if (meridiem == "pm" && hour in 1..11) hour += 12
                if (meridiem == "am" && hour == 12) hour = 0
                if (hour in 0..23 && min in 0..59) {
                    return DeviceCommand.SetAlarm(hour, min, null)
                }
            }

            // 4. Media controls
            when {
                lower in setOf("pause music", "pause media", "pause song", "stop music") ->
                    return DeviceCommand.MediaControl(MediaAction.PAUSE)
                lower in setOf("play music", "resume music", "resume media", "continue music") ->
                    return DeviceCommand.MediaControl(MediaAction.PLAY)
                lower in setOf("next song", "next track", "skip song", "skip track") ->
                    return DeviceCommand.MediaControl(MediaAction.NEXT)
                lower in setOf("previous song", "previous track", "last song", "go back track") ->
                    return DeviceCommand.MediaControl(MediaAction.PREVIOUS)
            }

            // 5. System quick panels & settings
            when {
                lower.contains("wi-fi") || lower.contains("wifi") -> {
                    if (lower.startsWith("open ") || lower.startsWith("turn ") || lower.startsWith("toggle ") || lower.startsWith("show ")) {
                        return DeviceCommand.OpenSystemPanel(SystemPanel.WIFI)
                    }
                }
                lower.contains("bluetooth") -> {
                    if (lower.startsWith("open ") || lower.startsWith("turn ") || lower.startsWith("toggle ") || lower.startsWith("show ")) {
                        return DeviceCommand.OpenSystemPanel(SystemPanel.BLUETOOTH)
                    }
                }
                lower in setOf("open sound settings", "open volume settings", "volume settings") ->
                    return DeviceCommand.OpenSystemPanel(SystemPanel.SOUND)
                lower in setOf("open display settings", "open brightness settings") ->
                    return DeviceCommand.OpenSystemPanel(SystemPanel.DISPLAY)
                lower in setOf("open battery settings", "battery settings") ->
                    return DeviceCommand.OpenSystemPanel(SystemPanel.BATTERY)
                lower in setOf("open settings", "launch settings", "open device settings") ->
                    return DeviceCommand.OpenSystemPanel(SystemPanel.SETTINGS)
                lower in setOf("open camera", "launch camera", "take a photo", "take a picture") ->
                    return DeviceCommand.OpenCamera
            }

            // 6. Generic "open <app>" / "launch <app>"
            openAppRegex.matchEntire(text)?.let { m ->
                val rawApp = m.groupValues[1].trim()
                // Ignore conceptual questions like "open source software" or overly long sentences
                val wordCount = rawApp.split(Regex("\\s+")).size
                if (rawApp.isNotBlank() && wordCount <= 4 && !rawApp.contains("?")) {
                    val normalized = APP_ALIASES[rawApp.lowercase(Locale.US)] ?: rawApp
                    return DeviceCommand.OpenApp(normalized)
                }
            }

            return null
        }

        /**
         * Fuzzy app-name matcher against installed launcher apps (packageName -> displayLabel).
         */
        fun findBestAppMatch(
            appQuery: String,
            installedApps: List<Pair<String, String>>
        ): Pair<String, String>? {
            val rawLower = appQuery.trim().lowercase(Locale.US)
            val query = APP_ALIASES[rawLower] ?: rawLower
            val compactQuery = query.replace(Regex("[^a-z0-9]"), "")
            if (compactQuery.isEmpty()) return null

            // 1. Exact label match
            installedApps.firstOrNull { (_, label) ->
                label.trim().lowercase(Locale.US) == query ||
                    label.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "") == compactQuery
            }?.let { return it }

            // 2. Known package match
            val knownPkg = KNOWN_APP_PACKAGES[query]
            if (knownPkg != null) {
                installedApps.firstOrNull { it.first == knownPkg }?.let { return it }
            }

            // 3. Prefix match on label
            installedApps.firstOrNull { (_, label) ->
                label.trim().lowercase(Locale.US).startsWith(query) ||
                    label.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "").startsWith(compactQuery)
            }?.let { return it }

            // 4. Whole-word or substring containment (shortest label wins so "YouTube" beats "YouTube Studio")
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
