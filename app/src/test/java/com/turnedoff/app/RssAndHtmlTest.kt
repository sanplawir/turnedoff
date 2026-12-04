package com.turnedoff.app

import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.sync.HtmlSanitizer
import com.turnedoff.app.sync.RssParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RssAndHtmlTest {

    @Test
    fun stripsScriptsAndDecodesHtmlEntities() {
        val raw = "<p>Hello &amp; <b>world</b>!<script>alert('xss')</script> &#39;Test&#39; &mdash; ok.</p>"
        val clean = HtmlSanitizer.toPlainText(raw)
        assertFalse(clean.contains("alert"))
        assertFalse(clean.contains("<p>"))
        assertTrue(clean.contains("Hello & world!"))
        assertTrue(clean.contains("'Test' — ok."))
    }

    @Test
    fun parsesRss20FeedCorrectly() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/">
              <channel>
                <title>Tech Daily</title>
                <item>
                  <title>New Offline AI Breakthrough</title>
                  <link>https://example.com/ai-offline</link>
                  <pubDate>Fri, 04 Dec 2026 10:30:00 +0000</pubDate>
                  <description><![CDATA[<p>Researchers shipped compact on-device models.</p>]]></description>
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val articles = RssParser.parse(xml, feedId = 1L, sourceName = "Tech Daily", category = FeedCategory.TECH)
        assertEquals(1, articles.size)
        assertEquals("New Offline AI Breakthrough", articles[0].title)
        assertEquals("https://example.com/ai-offline", articles[0].url)
        assertTrue(articles[0].content.contains("compact on-device models"))
        assertEquals(FeedCategory.TECH, articles[0].category)
    }

    @Test
    fun parsesAtom10FeedCorrectly() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Science Atom</title>
              <entry>
                <title>NASA Lunar Mission Update</title>
                <link rel="alternate" href="https://nasa.gov/artemis-update" />
                <updated>2026-12-04T08:00:00Z</updated>
                <summary>Mission engineers completed propulsion testing ahead of launch.</summary>
              </entry>
            </feed>
        """.trimIndent()

        val articles = RssParser.parse(xml, feedId = 2L, sourceName = "NASA", category = FeedCategory.SCIENCE)
        assertEquals(1, articles.size)
        assertEquals("NASA Lunar Mission Update", articles[0].title)
        assertEquals("https://nasa.gov/artemis-update", articles[0].url)
        assertNotNull(RssParser.parseDateMillis("2026-12-04T08:00:00Z"))
    }

    @Test
    fun parsesNestedXhtmlContentWithoutDroppingText() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>Nested Atom Story</title>
                <link rel="alternate" href="https://example.com/nested" />
                <updated>2026-12-04T09:00:00Z</updated>
                <content type="xhtml"><div><p>First sentence here.</p><p>Second sentence preserved.</p></div></content>
              </entry>
            </feed>
        """.trimIndent()

        val articles = RssParser.parse(xml, feedId = 3L, sourceName = "Atom Test", category = FeedCategory.WORLD)
        assertEquals(1, articles.size)
        assertTrue(articles[0].content.contains("First sentence here."))
        assertTrue(articles[0].content.contains("Second sentence preserved."))
    }
}
