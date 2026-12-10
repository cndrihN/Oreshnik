package com.cndrih.oreshnik.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserPanelLayoutPolicyTest {
    @Test
    fun inChatBrowserUsesCompactViewport() {
        assertEquals(240, BrowserPanelLayoutPolicy.VIEWPORT_HEIGHT_DP)
    }
}
