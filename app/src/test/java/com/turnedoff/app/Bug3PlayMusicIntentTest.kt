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

    @Test
    fun targetsInstalledRvxMusicAndYoutubeDirectlyWithoutPollutedQueryAndFlagsPlayAutomation() {
        ShadowLog.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)
        val shadowApp = Shadows.shadowOf(app)

        // Register RVX Music as an installed launcher app handling MEDIA_PLAY_FROM_SEARCH
        val rvxPkg = JarvisDeviceCommandExecutor.PKG_RVX_MUSIC
        val rvxComp = ComponentName(rvxPkg, "com.google.android.apps.youtube.music.activities.MusicActivity")
        shadowPm.addActivityIfNotPresent(rvxComp)
        shadowPm.addIntentFilterForActivity(
            rvxComp,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        )
        shadowPm.addIntentFilterForActivity(
            rvxComp,
            IntentFilter(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply { addCategory(Intent.CATEGORY_DEFAULT) }
        )

        // Register YouTube handling ACTION_SEARCH
        val ytComp = ComponentName(JarvisDeviceCommandExecutor.PKG_YOUTUBE, "com.google.android.youtube.SearchActivity")
        shadowPm.addActivityIfNotPresent(ytComp)
        shadowPm.addIntentFilterForActivity(
            ytComp,
            IntentFilter(Intent.ACTION_SEARCH).apply { addCategory(Intent.CATEGORY_DEFAULT) }
        )

        val executor = JarvisDeviceCommandExecutor(app)

        // 1. "Play nothing by Bruno Major in RVX Music" -> targets RVX Music with CLEAN query "nothing Bruno Major"
        val rvxCmd = JarvisDeviceCommandExecutor.parseCommand("Play nothing by Bruno Major in RVX Music")!!
        val rvxRes = executor.execute(rvxCmd, deviceControlPermitted = true)
        assertTrue(rvxRes.executed)
        assertEquals(rvxPkg, rvxRes.launchedPackage)
        assertTrue("RVX Music must trigger post-launch Play automation", rvxRes.needsPostLaunchPlayAutomation)
        val rvxIntent = shadowApp.nextStartedActivity
        assertNotNull(rvxIntent)
        assertEquals(rvxPkg, rvxIntent.`package`)
        assertEquals("nothing Bruno Major", rvxIntent.getStringExtra(SearchManager.QUERY))
        assertEquals("Bruno Major", rvxIntent.getStringExtra(MediaStore.EXTRA_MEDIA_ARTIST))
        assertFalse(rvxIntent.getStringExtra(SearchManager.QUERY)!!.contains("RVX", ignoreCase = true))

        // 2. "Play nothing by Bruno Major on YouTube" -> targets YouTube directly with CLEAN query & play automation
        val ytCmd = JarvisDeviceCommandExecutor.parseCommand("Play nothing by Bruno Major on YouTube")!!
        val ytRes = executor.execute(ytCmd, deviceControlPermitted = true)
        assertTrue(ytRes.executed)
        assertEquals(JarvisDeviceCommandExecutor.PKG_YOUTUBE, ytRes.launchedPackage)
        assertTrue("YouTube search results must trigger post-launch Play automation", ytRes.needsPostLaunchPlayAutomation)
        val ytIntent = shadowApp.nextStartedActivity
        assertNotNull(ytIntent)
        assertEquals(JarvisDeviceCommandExecutor.PKG_YOUTUBE, ytIntent.`package`)
        assertEquals("nothing Bruno Major", ytIntent.getStringExtra(SearchManager.QUERY))
        assertFalse(ytIntent.getStringExtra(SearchManager.QUERY)!!.contains("YouTube", ignoreCase = true))
    }

    @Test
    fun uiTreeNavigatorFindsMediaPlayButtonSearchResultsAndSuggestionsSafely() {
        val searchHeader = com.turnedoff.app.voice.UiNodeSnapshot(
            index = 0, packageName = "com.google.android.youtube", className = "android.widget.TextView",
            text = "nothing Bruno Major", contentDescription = "Search", viewIdResourceName = "com.google.android.youtube:id/search_query",
            isClickable = true, isEditable = false, isScrollable = false, isPassword = false, isFocused = false,
            boundsLeft = 100, boundsTop = 80, boundsRight = 900, boundsBottom = 170, clickableAncestorIndex = null
        )
        val adCard = com.turnedoff.app.voice.UiNodeSnapshot(
            index = 1, packageName = "com.google.android.youtube", className = "android.view.ViewGroup",
            text = "Sponsored · Music App Install Now", contentDescription = "Sponsored", viewIdResourceName = "ad_row",
            isClickable = true, isEditable = false, isScrollable = false, isPassword = false, isFocused = false,
            boundsLeft = 0, boundsTop = 260, boundsRight = 1080, boundsBottom = 480, clickableAncestorIndex = null
        )
        val songCard = com.turnedoff.app.voice.UiNodeSnapshot(
            index = 2, packageName = "com.google.android.youtube", className = "android.view.ViewGroup",
            text = "Bruno Major - Nothing (Official Audio)", contentDescription = "Bruno Major - Nothing · 3:12", viewIdResourceName = "video_item",
            isClickable = true, isEditable = false, isScrollable = false, isPassword = false, isFocused = false,
            boundsLeft = 0, boundsTop = 500, boundsRight = 1080, boundsBottom = 760, clickableAncestorIndex = null
        )
        val playStoreChip = com.turnedoff.app.voice.UiNodeSnapshot(
            index = 3, packageName = "app.rvx.android.apps.youtube.music", className = "android.widget.Button",
            text = "Add to playlist", contentDescription = "Add to playlist", viewIdResourceName = "add_playlist",
            isClickable = true, isEditable = false, isScrollable = false, isPassword = false, isFocused = false,
            boundsLeft = 40, boundsTop = 800, boundsRight = 400, boundsBottom = 880, clickableAncestorIndex = null
        )
        val playButton = com.turnedoff.app.voice.UiNodeSnapshot(
            index = 4, packageName = "app.rvx.android.apps.youtube.music", className = "android.widget.ImageButton",
            text = "", contentDescription = "Play", viewIdResourceName = "app.rvx.android.apps.youtube.music:id/fab_play",
            isClickable = true, isEditable = false, isScrollable = false, isPassword = false, isFocused = false,
            boundsLeft = 800, boundsTop = 780, boundsRight = 960, boundsBottom = 940, clickableAncestorIndex = null
        )
        val pauseButton = com.turnedoff.app.voice.UiNodeSnapshot(
            index = 5, packageName = "app.rvx.android.apps.youtube.music", className = "android.widget.ImageButton",
            text = "", contentDescription = "Pause song", viewIdResourceName = "player_pause",
            isClickable = true, isEditable = false, isScrollable = false, isPassword = false, isFocused = false,
            boundsLeft = 480, boundsTop = 1400, boundsRight = 600, boundsBottom = 1520, clickableAncestorIndex = null
        )

        val searchTree = listOf(searchHeader, adCard, songCard)
        val pickedResult = com.turnedoff.app.voice.UiTreeNavigator.findBestMediaResultNode(
            nodes = searchTree,
            song = "nothing",
            artist = "Bruno Major",
            rawSearchQuery = "nothing Bruno Major"
        )
        assertNotNull(pickedResult)
        assertEquals(2, pickedResult!!.index)

        val pickedPlay = com.turnedoff.app.voice.UiTreeNavigator.findMediaPlayButton(listOf(playStoreChip, playButton))
        assertNotNull(pickedPlay)
        assertEquals(4, pickedPlay!!.index)

        assertFalse(com.turnedoff.app.voice.UiTreeNavigator.isMediaAlreadyPlaying(listOf(playStoreChip, playButton)))
        assertTrue(com.turnedoff.app.voice.UiTreeNavigator.isMediaAlreadyPlaying(listOf(playStoreChip, pauseButton)))
    }
}
