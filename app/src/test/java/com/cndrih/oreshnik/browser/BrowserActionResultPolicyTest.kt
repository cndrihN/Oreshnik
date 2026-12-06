package com.cndrih.oreshnik.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserActionResultPolicyTest {
    @Test
    fun navigationAndClickErrorsAreFailures() {
        assertFalse(BrowserActionResultPolicy.isSuccessful("open", "URL required"))
        assertFalse(BrowserActionResultPolicy.isSuccessful("back", "No previous page"))
        assertFalse(BrowserActionResultPolicy.isSuccessful("click", "Click coordinates are outside the visible browser viewport."))
        assertFalse(BrowserActionResultPolicy.isSuccessful("tap", "x and y required"))
        assertFalse(BrowserActionResultPolicy.isSuccessful("navigate", "No active browser tab"))
        assertFalse(BrowserActionResultPolicy.isSuccessful("click", "Unsupported browser action"))
    }

    @Test
    fun onlyExpectedPositiveActionResultsSucceed() {
        assertTrue(BrowserActionResultPolicy.isSuccessful("navigate", "Opened website: example.com"))
        assertTrue(BrowserActionResultPolicy.isSuccessful("back", "Back"))
        assertTrue(BrowserActionResultPolicy.isSuccessful("click", "Tapped the browser page at (120,240)."))
        assertTrue(BrowserActionResultPolicy.isSuccessful("new_tab", "New tab opened"))
        assertTrue(BrowserActionResultPolicy.isSuccessful("close_tab", "Tab closed"))
        assertTrue(BrowserActionResultPolicy.isSuccessful("switch_tab", "Switched to tab 2"))
        assertTrue(BrowserActionResultPolicy.isSuccessful("find", "Search requested"))
        assertFalse(BrowserActionResultPolicy.isSuccessful("back", "Back failed: no history"))
    }
}
