package com.cndrih.oreshnik.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpReconnectPresentationPolicyTest {
    @Test
    fun automaticStartupReconnectDoesNotPresentConnectorUi() {
        assertFalse(McpReconnectPresentationPolicy.shouldPresentConnectionUi(automaticReconnect = true))
    }

    @Test
    fun userInitiatedConnectionStillPresentsConnectorUi() {
        assertTrue(McpReconnectPresentationPolicy.shouldPresentConnectionUi(automaticReconnect = false))
    }
}
