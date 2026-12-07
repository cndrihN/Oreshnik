package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchHtmlParserTest {
    @Test
    fun parsesGoogleHeadingResultsAndUnwrapsRedirects() {
        val html = """
            <div class="MjjYud">
              <a href="/url?q=https%3A%2F%2Fdocs.example.test%2Fguide&sa=U">
                <h3>Android <em>Guide</em></h3>
              </a>
              <div class="VwiC3b">Official developer documentation</div>
            </div>
        """.trimIndent()

        val hits = WebSearchHtmlParser.parseGoogleResults(html)

        assertEquals(1, hits.size)
        assertEquals("Android Guide", hits.single().title)
        assertEquals("https://docs.example.test/guide", hits.single().url)
        assertTrue(hits.single().snippet.contains("Official developer documentation"))
    }

    @Test
    fun parsesBingAlgorithmBlocks() {
        val html = """
            <li class="b_algo">
              <h2><a href="https://example.test/docs">Example documentation</a></h2>
              <p>Reference and API documentation.</p>
            </li>
        """.trimIndent()

        val hits = WebSearchHtmlParser.parseBingResults(html)

        assertEquals(1, hits.size)
        assertEquals("Example documentation", hits.single().title)
        assertEquals("https://example.test/docs", hits.single().url)
        assertTrue(hits.single().snippet.contains("Reference"))
    }

    @Test
    fun parsesDuckDuckGoHtmlAndLiteResultLayouts() {
        val html = """
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.test%2Fone">First result</a>
        """.trimIndent()
        val lite = """
            <a rel="nofollow" class="result-link" href="https://example.test/two">Second result</a>
        """.trimIndent()

        assertEquals("https://example.test/one", WebSearchHtmlParser.parseDuckDuckGoResults(html).single().url)
        assertEquals("Second result", WebSearchHtmlParser.parseDuckDuckGoLiteResults(lite).single().title)
    }

    @Test
    fun skipsSearchEngineNavigationAndInvalidUrls() {
        val html = """
            <a class="result-link" href="https://www.google.com/preferences">Preferences</a>
            <a class="result-link" href="javascript:alert(1)">Not a result</a>
            <a class="result-link" href="https://example.test/good">Good result</a>
        """.trimIndent()

        val hits = WebSearchHtmlParser.parseDuckDuckGoLiteResults(html)

        assertEquals(1, hits.size)
        assertEquals("https://example.test/good", hits.single().url)
    }

    @Test
    fun parsesGoogleImageThumbnailAndOriginalImageMetadata() {
        val html = """
            <a class="wXeWr" href="/imgres?imgurl=https%3A%2F%2Fimg.example.test%2Foriginal.jpg&imgrefurl=https%3A%2F%2Fexample.test%2Fphoto">
              <img alt="Google result photo" src="https://encrypted-tbn0.gstatic.com/images?q=tbn:example" data-iurl="https://img.example.test/original.jpg">
            </a>
        """.trimIndent()

        val image = WebSearchHtmlParser.parseGoogleImageResults(html).single()

        assertEquals("Google result photo", image.title)
        assertEquals("https://img.example.test/original.jpg", image.imageUrl)
        assertEquals("https://encrypted-tbn0.gstatic.com/images?q=tbn:example", image.previewUrl)
        assertEquals("https://example.test/photo", image.pageUrl)
    }

    @Test
    fun parsesBingImageMetadataAndLazyImageFallbacks() {
        val metadataHtml = """
            <a class="iusc" m="{&quot;murl&quot;:&quot;https://img.example.test/photo.jpg&quot;,&quot;turl&quot;:&quot;https://thumb.example.test/photo.jpg&quot;,&quot;purl&quot;:&quot;https://example.test/source&quot;,&quot;t&quot;:&quot;Photo title&quot;,&quot;desc&quot;:&quot;Photo description&quot;}"></a>
        """.trimIndent()
        val lazyHtml = """
            <a class="image-result" href="https://example.test/second">
              <img alt="Second photo" data-src="https://img.example.test/second.webp">
            </a>
        """.trimIndent()

        val metadata = WebSearchHtmlParser.parseBingImageResults(metadataHtml).single()
        val lazy = WebSearchHtmlParser.parseBingImageResults(lazyHtml).single()

        assertEquals("Photo title", metadata.title)
        assertEquals("https://img.example.test/photo.jpg", metadata.imageUrl)
        assertEquals("https://thumb.example.test/photo.jpg", metadata.previewUrl)
        assertEquals("https://example.test/source", metadata.pageUrl)
        assertEquals("Second photo", lazy.title)
        assertEquals("https://img.example.test/second.webp", lazy.imageUrl)
    }

    @Test
    fun identifiesSearchEngineVerificationPagesSeparatelyFromEmptyResults() {
        val google = """<title>Google Search</title><div>Our systems have detected unusual traffic from your computer network</div>"""
        val duckDuckGo = """<script src="https://duckduckgo.com/anomaly.js"></script><div>Automated requests</div>"""
        val bing = """<form id="challenge-form"><p>Please solve the puzzle to continue</p></form>"""
        val ordinaryEmptyPage = """<html><body><div>No results found</div></body></html>"""

        assertTrue(WebSearchHtmlParser.detectSearchChallengeReason(google, "Google").orEmpty().contains("unusual-traffic"))
        assertTrue(WebSearchHtmlParser.detectSearchChallengeReason(duckDuckGo, "DuckDuckGo").orEmpty().contains("automated-access"))
        assertTrue(WebSearchHtmlParser.detectSearchChallengeReason(bing, "Bing").orEmpty().contains("human-verification"))
        assertEquals(null, WebSearchHtmlParser.detectSearchChallengeReason(ordinaryEmptyPage, "Google"))
    }

    @Test
    fun htmlTextCleanerSkipsUnclosedExecutableContentWithoutRecursiveParsing() {
        val html = "<main><p>Visible article text</p><script>" + "hostile-content;".repeat(40_000)
        val cleaned = WebSearchHtmlParser.cleanHtmlToText(html)

        assertTrue(cleaned.contains("Visible article text"))
        assertFalse(cleaned.contains("hostile-content"))
    }

    @Test
    fun htmlTextCleanerHandlesDeeplyNestedMarkupAndSuppressesHiddenElements() {
        val nested = "<div>".repeat(8_000) + "Visible" + "</div>".repeat(8_000)
        val html = "<html><body>$nested<style>hidden style text</style><p>Tail</p></body></html>"
        val cleaned = WebSearchHtmlParser.cleanHtmlToText(html)

        assertTrue(cleaned.contains("Visible"))
        assertTrue(cleaned.contains("Tail"))
        assertFalse(cleaned.contains("hidden style text"))
    }

    @Test
    fun contentTypePolicyAcceptsTextAndJsonButRejectsBinaryArchivesAndDocuments() {
        assertTrue(WebSearchHtmlParser.isTextualContentType("text/html; charset=UTF-8"))
        assertTrue(WebSearchHtmlParser.isTextualContentType("application/json"))
        assertTrue(WebSearchHtmlParser.isTextualContentType("application/problem+json"))
        assertTrue(WebSearchHtmlParser.isTextualContentType(null))
        assertFalse(WebSearchHtmlParser.isTextualContentType("application/pdf"))
        assertFalse(WebSearchHtmlParser.isTextualContentType("application/zip"))
        assertFalse(WebSearchHtmlParser.isTextualContentType("application/octet-stream"))
    }

    @Test
    fun binarySignatureSniffRejectsFilesEvenWithoutContentType() {
        assertTrue(WebSearchHtmlParser.isLikelyBinaryPayload("%PDF-1.7".toByteArray()))
        assertTrue(WebSearchHtmlParser.isLikelyBinaryPayload(byteArrayOf(0x50, 0x4b, 0x03, 0x04)))
        assertTrue(WebSearchHtmlParser.isLikelyBinaryPayload(byteArrayOf(0x1f, 0x8b.toByte())))
        assertFalse(WebSearchHtmlParser.isLikelyBinaryPayload("<html>Readable page</html>".toByteArray()))
        assertFalse(WebSearchHtmlParser.isLikelyBinaryPayload("{\"ok\":true}".toByteArray()))
    }
}
