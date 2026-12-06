package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Test

class WebSearchToolDefinitionsTest {
    @Test
    fun imageVerificationExposesOnlyImageSearch() {
        val definitions = WebSearch.imageVerificationToolDefinitions()
        val names = (0 until definitions.length()).mapNotNull { index ->
            definitions.optJSONObject(index)
                ?.optJSONObject("function")
                ?.optString("name")
        }

        assertEquals(listOf(WebSearch.IMAGE_SEARCH), names)
    }

    @Test
    fun fullWebSearchStillExposesTextFetchAndImageSearch() {
        val definitions = WebSearch.toolDefinitions()
        val names = (0 until definitions.length()).mapNotNull { index ->
            definitions.optJSONObject(index)
                ?.optJSONObject("function")
                ?.optString("name")
        }

        assertEquals(
            listOf(
                WebSearch.SEARCH,
                WebSearch.FETCH,
                WebSearch.IMAGE_SEARCH,
                WebSearch.VIDEO_SEARCH,
                WebSearch.FILE_SEARCH
            ),
            names
        )
    }
}
