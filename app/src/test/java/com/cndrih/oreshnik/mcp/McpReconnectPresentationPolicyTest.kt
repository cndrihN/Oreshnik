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
    fun offlineStartupSkipsAutomaticReconnect() {
        assertFalse(
            McpReconnectPresentationPolicy.shouldAttemptAutomaticReconnect(
                profileEnabled = true,
                accountConnected = true,
                hasValidatedInternet = false
            )
        )
    }

    @Test
    fun disabledProfilesAndDisconnectedAccountsAreNotReconnected() {
        assertFalse(
            McpReconnectPresentationPolicy.shouldAttemptAutomaticReconnect(
                profileEnabled = false,
                accountConnected = true,
                hasValidatedInternet = true
            )
        )
        assertFalse(
            McpReconnectPresentationPolicy.shouldAttemptAutomaticReconnect(
                profileEnabled = true,
                accountConnected = false,
                hasValidatedInternet = true
            )
        )
    }

    @Test
    fun onlineConnectedEnabledProfileCanReconnect() {
        assertTrue(
            McpReconnectPresentationPolicy.shouldAttemptAutomaticReconnect(
                profileEnabled = true,
                accountConnected = true,
                hasValidatedInternet = true
            )
        )
    }

    @Test
    fun userInitiatedConnectionStillPresentsConnectorUi() {
        assertTrue(McpReconnectPresentationPolicy.shouldPresentConnectionUi(automaticReconnect = false))
    }
}
