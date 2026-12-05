package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserSearchArgumentsTest {
    @Test
    fun prefersCanonicalQuery() {
        val result = normalizeBrowserSearchQuery(
            mapOf("query" to "primary term", "text" to "other term", "exact_phrase" to "exact term")
        )
        assertEquals("primary term", result.query)
        assertEquals("query", result.sourceArgument)
    }

    @Test
    fun supportsCommonModelArgumentAliases() {
        assertEquals("search term", normalizeBrowserSearchQuery(mapOf("search_query" to "search term")).query)
        assertEquals("q term", normalizeBrowserSearchQuery(mapOf("q" to "q term")).query)
        assertEquals("text term", normalizeBrowserSearchQuery(mapOf("text" to "text term")).query)
        assertEquals("value term", normalizeBrowserSearchQuery(mapOf("value" to "value term")).query)
    }

    @Test
    fun usesExactPhraseOnlyWhenCanonicalQueryIsMissing() {
        val result = normalizeBrowserSearchQuery(mapOf("exact_phrase" to "phrase from model"))
        assertEquals("phrase from model", result.query)
        assertEquals("exact_phrase", result.sourceArgument)
    }

    @Test
    fun returnsEmptyForMissingSearchText() {
        val result = normalizeBrowserSearchQuery(mapOf("action" to "search", "engine" to "google"))
        assertEquals("", result.query)
        assertEquals("", result.sourceArgument)
    }
}
