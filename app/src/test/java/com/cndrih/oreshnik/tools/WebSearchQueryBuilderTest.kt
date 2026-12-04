package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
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
}
