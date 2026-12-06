package com.turnedoff.app

import android.app.Application
import android.app.SearchManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.turnedoff.app.voice.DeviceCommand
import com.turnedoff.app.voice.JarvisDeviceCommandExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Bug3PlayMusicIntentTest {

    @Test
    fun firesProperMediaPlayFromSearchIntentWithArtistTitleFocusAndLogsResolution() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)
        val shadowApp = Shadows.shadowOf(app)

        // Register Spotify handling MEDIA_PLAY_FROM_SEARCH
        val spotifyComp = ComponentName(JarvisDeviceCommandExecutor.PKG_SPOTIFY, "com.spotify.music.MainActivity")
        shadowPm.addActivityIfNotPresent(spotifyComp)
        shadowPm.addIntentFilterForActivity(
            spotifyComp,
            IntentFilter(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
            }
        )

        val executor = JarvisDeviceCommandExecutor(app)
        val cmd = JarvisDeviceCommandExecutor.parseCommand("play Blinding Lights by The Weeknd in music")
        assertEquals(DeviceCommand.PlayMusic("Blinding Lights", "The Weeknd", "music"), cmd)

        val result = executor.execute(cmd!!, deviceControlPermitted = true)
        assertTrue("Expected media intent launch to succeed, got: ${result.displayMessage}", result.executed)

        val startedIntent = shadowApp.nextStartedActivity
        assertNotNull("Expected an Android Intent to be launched", startedIntent)
        assertEquals(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH, startedIntent.action)
        assertEquals(JarvisDeviceCommandExecutor.PKG_SPOTIFY, startedIntent.`package`)
        assertEquals(MediaStore.Audio.Media.ENTRY_CONTENT_TYPE, startedIntent.getStringExtra(MediaStore.EXTRA_MEDIA_FOCUS))
        assertEquals("Blinding Lights", startedIntent.getStringExtra(MediaStore.EXTRA_MEDIA_TITLE))
        assertEquals("The Weeknd", startedIntent.getStringExtra(MediaStore.EXTRA_MEDIA_ARTIST))
        assertEquals("Blinding Lights The Weeknd", startedIntent.getStringExtra(SearchManager.QUERY))

        val logs = ShadowLog.getLogsForTag("JarvisPipeline").map { it.msg }
        assertTrue(logs.any { it.contains("MEDIA_PLAY_FROM_SEARCH(com.spotify.music)") && it.contains("resolved=true") })
    }

    @Test
    fun fallsBackToDeepLinkWhenMediaPlayFromSearchDoesNotResolveAndReportsErrorWhenNothingResolves() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)
        val shadowApp = Shadows.shadowOf(app)

        // Register ONLY Spotify deep link (spotify:search:...), NOT MEDIA_PLAY_FROM_SEARCH
        val spotifyDeepComp = ComponentName(JarvisDeviceCommandExecutor.PKG_SPOTIFY, "com.spotify.music.DeepLinkActivity")
        shadowPm.addActivityIfNotPresent(spotifyDeepComp)
        shadowPm.addIntentFilterForActivity(
            spotifyDeepComp,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("spotify")
            }
        )

        val executor = JarvisDeviceCommandExecutor(app)
        val res = executor.execute(
            DeviceCommand.PlayMusic(song = "Yellow", artist = "Coldplay", appHint = "spotify"),
            deviceControlPermitted = true
        )
        assertTrue(res.executed)

        val launched = shadowApp.nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(Uri.parse("spotify:search:Yellow%20Coldplay"), launched.data)

        val logs = ShadowLog.getLogsForTag("JarvisPipeline").map { it.msg }
        assertTrue(logs.any { it.contains("MEDIA_PLAY_FROM_SEARCH(com.spotify.music)") && it.contains("resolved=false") })
        assertTrue(logs.any { it.contains("DEEP_LINK(spotify_uri:") && it.contains("resolved=true") })
    }

    @Test
    fun reportsVisibleErrorAndLogsWhenNoMusicAppOrBrowserResolves() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val executor = JarvisDeviceCommandExecutor(app)

        val failRes = executor.execute(
            DeviceCommand.PlayMusic(song = "Yellow", artist = "Coldplay", appHint = "youtube music"),
            deviceControlPermitted = true
        )
        assertFalse(failRes.executed)
        assertTrue(failRes.displayMessage.contains("couldn't start music playback"))
        val errLogs = ShadowLog.getLogsForTag("JarvisPipeline")
            .filter { it.type >= android.util.Log.ERROR }
            .map { it.msg }
        assertTrue(errLogs.any { it.contains("couldn't start music playback") })
    }
}
