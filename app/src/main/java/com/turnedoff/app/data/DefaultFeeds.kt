package com.turnedoff.app.data

object DefaultFeeds {
    val curatedFeeds: List<FeedSource> = listOf(
        FeedSource(
            name = "BBC World News",
            url = "https://feeds.bbci.co.uk/news/world/rss.xml",
            category = FeedCategory.WORLD,
            enabled = true
        ),
        FeedSource(
            name = "NPR World",
            url = "https://feeds.npr.org/1004/rss.xml",
            category = FeedCategory.WORLD,
            enabled = true
        ),
        FeedSource(
            name = "Ars Technica",
            url = "https://feeds.arstechnica.com/arstechnica/index",
            category = FeedCategory.TECH,
            enabled = true
        ),
        FeedSource(
            name = "The Verge",
            url = "https://www.theverge.com/rss/index.xml",
            category = FeedCategory.TECH,
            enabled = true
        ),
        FeedSource(
            name = "Hacker News Frontpage",
            url = "https://hnrss.org/frontpage",
            category = FeedCategory.TECH,
            enabled = false
        ),
        FeedSource(
            name = "NASA Breaking News",
            url = "https://www.nasa.gov/rss/dyn/breaking_news.rss",
            category = FeedCategory.SCIENCE,
            enabled = true
        ),
        FeedSource(
            name = "ScienceDaily Top",
            url = "https://www.sciencedaily.com/rss/top/science.xml",
            category = FeedCategory.SCIENCE,
            enabled = true
        ),
        FeedSource(
            name = "CNBC Top Business",
            url = "https://search.cnbc.com/rs/search/combinedcms/view.xml?partnerId=wrss01&id=100003114",
            category = FeedCategory.BUSINESS,
            enabled = true
        ),
        FeedSource(
            name = "BBC Sport",
            url = "https://feeds.bbci.co.uk/sport/rss.xml",
            category = FeedCategory.SPORTS,
            enabled = true
        )
    )
}
