package com.turnedoff.app.sync

import com.turnedoff.app.data.Article
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.security.UrlSecurityValidator
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.SAXParserFactory

object RssParser {

    private const val MAX_ITEMS_PER_FEED = 30

    private val dateFormats = listOf(
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "EEE, d MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "dd MMM yyyy HH:mm:ss Z",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd HH:mm:ss"
    )

    fun parse(
        xmlContent: String,
        feedId: Long,
        sourceName: String,
        category: FeedCategory,
        nowMillis: Long = System.currentTimeMillis()
    ): List<Article> {
        if (xmlContent.isBlank()) return emptyList()
        val articles = mutableListOf<Article>()

        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            // Hardening against XML External Entity (XXE) & external DTD attacks
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }

        val parser = factory.newSAXParser()
        val handler = object : DefaultHandler() {
            private var inEntry = false
            private val tagStack = ArrayDeque<String>()
            private val titleBuf = StringBuilder()
            private val linkBuf = StringBuilder()
            private val descBuf = StringBuilder()
            private val contentBuf = StringBuilder()
            private val pubDateBuf = StringBuilder()
            private val sourceBuf = StringBuilder()

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
                // Strictly block any external entity resolution
                return InputSource(StringReader(""))
            }

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                if (articles.size >= MAX_ITEMS_PER_FEED) return
                val tag = (localName?.takeIf { it.isNotBlank() } ?: qName.orEmpty())
                    .substringAfter(':')
                    .lowercase(Locale.US)
                tagStack.addLast(tag)

                if (tag == "item" || tag == "entry") {
                    inEntry = true
                    titleBuf.setLength(0)
                    linkBuf.setLength(0)
                    descBuf.setLength(0)
                    contentBuf.setLength(0)
                    pubDateBuf.setLength(0)
                    sourceBuf.setLength(0)
                } else if (inEntry && tag == "link" && attributes != null) {
                    val href = attributes.getValue("href")
                    val rel = attributes.getValue("rel")
                    if (!href.isNullOrBlank() && (rel.isNullOrBlank() || rel == "alternate")) {
                        linkBuf.setLength(0)
                        linkBuf.append(href.trim())
                    }
                }
            }

            override fun characters(ch: CharArray?, start: Int, length: Int) {
                if (!inEntry || ch == null || length <= 0 || articles.size >= MAX_ITEMS_PER_FEED) return
                val activeTag = tagStack.lastOrNull().orEmpty()
                when {
                    activeTag == "title" && "image" !in tagStack && "author" !in tagStack -> titleBuf.append(ch, start, length)
                    activeTag == "link" -> if (linkBuf.isEmpty()) linkBuf.append(ch, start, length)
                    "encoded" in tagStack || "content" in tagStack -> contentBuf.append(ch, start, length)
                    "description" in tagStack || "summary" in tagStack -> descBuf.append(ch, start, length)
                    activeTag in setOf("pubdate", "published", "updated", "date") -> if (pubDateBuf.isEmpty()) pubDateBuf.append(ch, start, length)
                    activeTag == "source" -> sourceBuf.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val tag = (localName?.takeIf { it.isNotBlank() } ?: qName.orEmpty())
                    .substringAfter(':')
                    .lowercase(Locale.US)

                if (inEntry && (tag == "item" || tag == "entry") && articles.size < MAX_ITEMS_PER_FEED) {
                    val cleanTitle = HtmlSanitizer.toPlainText(titleBuf.toString(), maxLength = 300)
                    val contentRaw = if (contentBuf.length > descBuf.length) contentBuf.toString() else descBuf.toString()
                    val cleanContent = HtmlSanitizer.toPlainText(contentRaw, maxLength = 6000)
                    val cleanSummary = HtmlSanitizer.summarizeSnippet(
                        cleanContent.ifBlank { cleanTitle },
                        maxChars = 320
                    )
                    val cleanUrl = linkBuf.toString().trim()
                    val resolvedSource = HtmlSanitizer.toPlainText(sourceBuf.toString(), 80).ifBlank { sourceName }
                    if (cleanTitle.isNotBlank()) {
                        val publishedAt = parseDateMillis(pubDateBuf.toString().trim()) ?: nowMillis
                        val hashInput = "${cleanTitle.lowercase(Locale.US)}|${cleanUrl.lowercase(Locale.US).ifBlank { resolvedSource.lowercase(Locale.US) }}"
                        articles.add(
                            Article(
                                feedId = feedId,
                                title = cleanTitle,
                                summary = cleanSummary,
                                content = cleanContent.ifBlank { cleanTitle },
                                url = cleanUrl,
                                sourceName = resolvedSource,
                                category = category,
                                publishedAt = publishedAt,
                                syncedAt = nowMillis,
                                contentHash = UrlSecurityValidator.sha256Hex(hashInput)
                            )
                        )
                    }
                    inEntry = false
                }
                if (tagStack.isNotEmpty()) tagStack.removeLast()
            }
        }

        val cleanedXml = xmlContent.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        parser.parse(InputSource(StringReader(cleanedXml)), handler)
        return articles
    }

    internal fun parseDateMillis(raw: String): Long? {
        if (raw.isBlank()) return null
        val cleaned = raw.trim().replace("GMT", "+0000").replace("UTC", "+0000")
        for (pattern in dateFormats) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = true
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val parsed = sdf.parse(cleaned)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
                // try next pattern
            }
        }
        return null
    }
}
