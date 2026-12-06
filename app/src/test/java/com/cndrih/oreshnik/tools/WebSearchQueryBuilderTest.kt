package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchQueryBuilderTest {

    @Test
    fun composesPublicSearchFiltersAndOperators() {
        val query = WebSearchQueryBuilder.buildQuery(
            query = "Android app documentation",
            site = "docs.example.com",
            fileType = "pdf",
            exactPhrase = "Material Design",
            excludeTerms = listOf("template", "free"),
            after = "2026-01-01",
            before = "2026-12-31",
            operators = "inurl:guide intitle:\"Android app\" unsupported:ignored"
        )

        assertTrue(query.contains("Android app documentation"))
        assertTrue(query.contains("\"Material Design\""))
        assertTrue(query.contains("site:docs.example.com"))
        assertTrue(query.contains("filetype:pdf"))
        assertTrue(query.contains("after:2026-01-01"))
        assertTrue(query.contains("before:2026-12-31"))
        assertTrue(query.contains("-template"))
        assertTrue(query.contains("-free"))
        assertTrue(query.contains("inurl:guide"))
        assertTrue(query.contains("intitle:\"Android app\""))
        assertFalse(query.contains("unsupported:ignored"))
    }

    @Test
    fun advancedModeIncludesBroadAndExactPhraseVariants() {
        val variants = WebSearchQueryBuilder.buildVariants(
            query = "Android app development",
            mode = "advanced"
        )

        assertTrue(variants.size >= 2)
        assertTrue(variants.first() == "Android app development")
        assertTrue(variants.contains("\"Android app development\""))
    }

    @Test
    fun deepModeAddsTitleFocusedVariation() {
        val variants = WebSearchQueryBuilder.buildVariants(
            query = "Android app development",
            mode = "deep"
        )

        assertTrue(variants.size <= 3)
        assertTrue(variants.any { it.contains("intitle:\"Android app development\"") })
    }

    @Test
    fun quickModeDoesNotExpandQueryAndInvalidFiltersAreIgnored() {
        val quick = WebSearchQueryBuilder.buildVariants(
            query = "public Android docs",
            mode = "quick",
            site = "not a valid host",
            fileType = "../secrets",
            after = "last-week",
            operators = "unknown:value"
        )

        assertTrue(quick.size == 1)
        assertFalse(quick.first().contains("site:"))
        assertFalse(quick.first().contains("filetype:"))
        assertFalse(quick.first().contains("after:"))
        assertFalse(quick.first().contains("unknown:value"))
    }

    @Test
    fun advancedAndDeepModesPreserveInlineGoogleDorkOperators() {
        val dork = "site:example.gov filetype:pdf inurl:reports after:2026-01-01"

        val advanced = WebSearchQueryBuilder.buildVariants(dork, mode = "advanced")
        val deep = WebSearchQueryBuilder.buildVariants(dork, mode = "deep")

        assertEquals(listOf(dork), advanced)
        assertEquals(listOf(dork), deep)
        assertTrue(WebSearchQueryBuilder.containsPublicSearchOperators(dork))
        assertFalse(WebSearchQueryBuilder.allowsWikipediaFallback(dork))
    }

    @Test
    fun supportsExtensionAndInAnchorOperatorFields() {
        val query = WebSearchQueryBuilder.buildQuery(
            query = "public documentation",
            operators = "ext:pdf inanchor:download"
        )

        assertTrue(query.contains("filetype:pdf"))
        assertTrue(query.contains("inanchor:download"))
    }

    @Test
    fun wikipediaFallbackIsOnlyAllowedForUnconstrainedNaturalLanguageSearch() {
        assertTrue(WebSearchQueryBuilder.allowsWikipediaFallback("Android developer documentation"))
        assertFalse(WebSearchQueryBuilder.allowsWikipediaFallback("site:example.gov public records"))
        assertFalse(WebSearchQueryBuilder.allowsWikipediaFallback("public records", site = "example.gov"))
        assertFalse(WebSearchQueryBuilder.allowsWikipediaFallback("public records", fileType = "pdf"))
        assertFalse(WebSearchQueryBuilder.allowsWikipediaFallback("public records", operators = "inurl:download"))
        assertFalse(WebSearchQueryBuilder.allowsWikipediaFallback("public records", after = "2026-01-01"))
    }

    @Test
    fun acceptsWildcardSubdomainsInSiteOperators() {
        val query = WebSearchQueryBuilder.buildQuery(
            query = "public records",
            operators = "site:*.example.gov"
        )
        assertTrue(query.contains("site:*.example.gov"))

        val variants = WebSearchQueryBuilder.buildVariants(
            query = "site:*.example.gov public records",
            mode = "deep"
        )
        assertEquals(listOf("site:*.example.gov public records"), variants)
    }
}
