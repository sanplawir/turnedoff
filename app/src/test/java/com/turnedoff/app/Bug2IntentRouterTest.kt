package com.turnedoff.app

import com.turnedoff.app.voice.AppStep
import com.turnedoff.app.voice.DeviceCommand
import com.turnedoff.app.voice.JarvisDeviceCommandExecutor
import com.turnedoff.app.voice.MediaAction
import com.turnedoff.app.voice.SystemPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Deterministic rule-based intent router verification (36 sample phrases across every category).
 * Confirms device actions are decided deterministically BEFORE the LLM, and Q&A falls back to LLM.
 */
class Bug2IntentRouterTest {

    @Test
    fun routesAtLeast30RealWorldPhrasesDeterministically() {
        val commandCases: List<Pair<String, DeviceCommand>> = listOf(
            // Play music (song + artist, app hints, direct)
            "play Blinding Lights by The Weeknd in music" to
                DeviceCommand.PlayMusic(song = "Blinding Lights", artist = "The Weeknd", appHint = "music"),
            "play Bohemian Rhapsody by Queen on Spotify" to
                DeviceCommand.PlayMusic(song = "Bohemian Rhapsody", artist = "Queen", appHint = "spotify"),
            "play Shape of You by Ed Sheeran on YouTube Music" to
                DeviceCommand.PlayMusic(song = "Shape of You", artist = "Ed Sheeran", appHint = "youtube music"),
            "play Yellow by Coldplay" to
                DeviceCommand.PlayMusic(song = "Yellow", artist = "Coldplay", appHint = null),
            "put on Hotel California by Eagles in Spotify" to
                DeviceCommand.PlayMusic(song = "Hotel California", artist = "Eagles", appHint = "spotify"),
            "play Numb in music" to
                DeviceCommand.PlayMusic(song = "Numb", artist = null, appHint = "music"),
            "play Lose Yourself" to
                DeviceCommand.PlayMusic(song = "Lose Yourself", artist = null, appHint = null),

            // Flashlight
            "turn on flashlight" to DeviceCommand.Flashlight(turnOn = true),
            "turn off flashlight" to DeviceCommand.Flashlight(turnOn = false),
            "flashlight on" to DeviceCommand.Flashlight(turnOn = true),
            "switch off the torch" to DeviceCommand.Flashlight(turnOn = false),

            // Alarm & Timer
            "set a timer for 5 minutes" to DeviceCommand.SetTimer(300, null),
            "set a 10 minute timer" to DeviceCommand.SetTimer(600, null),
            "countdown 90 seconds" to DeviceCommand.SetTimer(90, null),
            "set an alarm for 7 am" to DeviceCommand.SetAlarm(7, 0, null),
            "wake me up at 6:30 in the morning" to DeviceCommand.SetAlarm(6, 30, null),
            "set an alarm for 8:15 pm" to DeviceCommand.SetAlarm(20, 15, null),

            // Call / Dial
            "call 911" to DeviceCommand.DialCall("911", isPhoneNumber = true),
            "dial +1 555-234-5678" to DeviceCommand.DialCall("+1 555-234-5678", isPhoneNumber = true),
            "call Mom" to DeviceCommand.DialCall("Mom", isPhoneNumber = false),

            // Open app
            "open YouTube" to DeviceCommand.OpenApp("youtube"),
            "launch Spotify" to DeviceCommand.OpenApp("spotify"),
            "open Notes app" to DeviceCommand.OpenApp("notes"),
            "start Calculator" to DeviceCommand.OpenApp("calculator"),

            // Settings & system panels
            "open Settings" to DeviceCommand.OpenSystemPanel(SystemPanel.SETTINGS),
            "open Wi-Fi settings" to DeviceCommand.OpenSystemPanel(SystemPanel.WIFI),
            "open Bluetooth" to DeviceCommand.OpenSystemPanel(SystemPanel.BLUETOOTH),
            "open battery settings" to DeviceCommand.OpenSystemPanel(SystemPanel.BATTERY),
            "open display settings" to DeviceCommand.OpenSystemPanel(SystemPanel.DISPLAY),
            "open camera" to DeviceCommand.OpenCamera,

            // Search
            "search Android Kotlin coroutines on Google" to DeviceCommand.SearchGoogle("Android Kotlin coroutines"),
            "google best coffee near me" to DeviceCommand.SearchGoogle("best coffee near me"),
            "search lofi beats on YouTube" to DeviceCommand.SearchYouTube("lofi beats"),
            "navigate to nearest pharmacy" to DeviceCommand.SearchMaps("nearest pharmacy"),

            // Media transport & cross-app automation
            "pause music" to DeviceCommand.MediaControl(MediaAction.PAUSE),
            "next track" to DeviceCommand.MediaControl(MediaAction.NEXT),
            "find in notes app the title \"steam app\" and open it" to
                DeviceCommand.AppTask("notes", listOf(AppStep.SearchAndOpen("steam app")))
        )

        assertEquals(37, commandCases.size)
        for ((phrase, expected) in commandCases) {
            assertEquals("Failed on phrase: \"$phrase\"", expected, JarvisDeviceCommandExecutor.parseCommand(phrase))
        }

        // Conversational & informational Q&A MUST return null (falls back to LLM Q&A)
        val qaPhrases = listOf(
            "What is a black hole?",
            "How do I turn on flashlight on Android?",
            "Who sang Bohemian Rhapsody?",
            "Explain quantum entanglement simply",
            "Why is the sky blue?",
            "Tell me about the history of Rome"
        )
        for (q in qaPhrases) {
            assertNull("Q&A phrase must NOT route to device control: \"$q\"", JarvisDeviceCommandExecutor.parseCommand(q))
        }
    }

    @Test
    fun parsesCompoundPlayCommandsCustomMusicAppsAndLyricPrepositionsAccurately() {
        // Exact phrases from user videos 1, 2, and 3!
        assertEquals(
            DeviceCommand.PlayMusic(song = "nothing", artist = "Bruno Major", appHint = "rvx music"),
            JarvisDeviceCommandExecutor.parseCommand("Open RVX Music and play Bruno Major song nothing")
        )
        assertEquals(
            DeviceCommand.PlayMusic(song = "nothing", artist = "Bruno Major", appHint = "rvx music"),
            JarvisDeviceCommandExecutor.parseCommand("Play nothing by Bruno Major in RVX Music")
        )
        assertEquals(
            DeviceCommand.PlayMusic(song = "nothing", artist = "Bruno Major", appHint = "youtube"),
            JarvisDeviceCommandExecutor.parseCommand("Play nothing by Bruno Major on YouTube")
        )
        assertEquals(
            DeviceCommand.PlayMusic(song = "Yellow", artist = "Coldplay", appHint = "spotify"),
            JarvisDeviceCommandExecutor.parseCommand("Open Spotify and play Yellow by Coldplay")
        )
        assertEquals(
            DeviceCommand.PlayMusic(song = "nothing", artist = "Bruno Major", appHint = null),
            JarvisDeviceCommandExecutor.parseCommand("Play Bruno Major's song nothing")
        )
        // Song titles containing "in" / "on" must NOT be mistaken for an app name!
        assertEquals(
            DeviceCommand.PlayMusic(song = "Dancing in the Dark", artist = "Bruce Springsteen", appHint = null),
            JarvisDeviceCommandExecutor.parseCommand("Play Dancing in the Dark by Bruce Springsteen")
        )
        assertEquals(
            DeviceCommand.PlayMusic(song = "Walking on Sunshine", artist = null, appHint = null),
            JarvisDeviceCommandExecutor.parseCommand("Play Walking on Sunshine")
        )
    }
}
