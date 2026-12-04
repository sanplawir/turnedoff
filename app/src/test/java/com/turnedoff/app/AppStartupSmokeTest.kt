package com.turnedoff.app

import android.os.Build
import com.turnedoff.app.data.Article
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.ui.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE], application = TurnedOffApp::class)
class AppStartupSmokeTest {

    @Test
    fun launchesApplicationDatabaseViewModelAndMainActivityWithoutCrashing() {
        val app = RuntimeEnvironment.getApplication() as TurnedOffApp
        assertNotNull(app.database)
        assertNotNull(app.preferences)
        assertNotNull(app.syncRepository)
        assertNotNull(app.updateChecker)

        // Verify SQLite DB creates, seeds default feeds, inserts/searches articles, and handles queue/chat
        val feeds = app.database.getAllFeeds()
        assertTrue("Expected seeded default feeds", feeds.isNotEmpty())

        val inserted = app.database.upsertArticles(
            listOf(
                Article(
                    feedId = feeds.first().id,
                    title = "Offline AI Launch Test Story",
                    summary = "turnedoff indexes news locally using SQLite FTS5.",
                    content = "turnedoff indexes news locally using SQLite FTS5 for zero-signal search.",
                    url = "https://example.com/startup-test",
                    sourceName = "Test Wire",
                    category = FeedCategory.TECH,
                    publishedAt = System.currentTimeMillis(),
                    syncedAt = System.currentTimeMillis(),
                    contentHash = "startup-test-hash-001"
                )
            )
        )
        assertEquals(1, inserted)
        assertEquals(1, app.database.getArticleCount())
        assertTrue(app.database.getRecentArticles(10).isNotEmpty())
        assertTrue(app.database.searchArticlesFts("\"sqlite\"*", limit = 5).isNotEmpty())
        assertTrue(app.database.getDatabaseSizeBytes() >= 0L)

        // Verify broad online knowledge auto-learning persists into offline vault for later offline recall
        val wikiSample = com.turnedoff.app.sync.BroadKnowledgeFetcher.parseWikipediaSummary(
            """{"title":"Photosynthesis","extract":"Photosynthesis converts sunlight into chemical energy in green plants."}""",
            FeedCategory.SCIENCE,
            System.currentTimeMillis()
        )
        assertNotNull(wikiSample)
        assertEquals(1, app.database.upsertArticles(listOf(wikiSample!!)))
        assertTrue(app.ragEngine.retrieve("how does photosynthesis work").hasStrongMatch)

        // Verify explicit non-reflective ViewModel factory works
        val vm = MainViewModel.factory(app).create(MainViewModel::class.java)
        assertNotNull(vm)

        // Launch MainActivity through full Android lifecycle
        val controller = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .visible()

        val activity = controller.get()
        assertNotNull(activity)
        controller.pause().stop().destroy()
    }
}
