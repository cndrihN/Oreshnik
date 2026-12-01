package com.cndrih.oreshnik.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpServerProfileTest {
    @Test
    fun allowsDisabledConnectorPlaceholderWithoutEndpoint() {
        val profile = McpServerProfile(
            id = "default-linkedin",
            name = "LinkedIn",
            endpoint = "",
            enabled = false
        )
        assertTrue(isValidMcpServerProfile(profile))
    }

    @Test
    fun rejectsEnabledConnectorWithoutEndpoint() {
        val profile = McpServerProfile(
            id = "custom-server",
            name = "Custom server",
            endpoint = "",
            enabled = true
        )
        assertFalse(isValidMcpServerProfile(profile))
    }

    @Test
    fun rejectsNonHttpEndpoint() {
        val profile = McpServerProfile(
            id = "custom-server",
            name = "Custom server",
            endpoint = "file:///private/mcp",
            enabled = false
        )
        assertFalse(isValidMcpServerProfile(profile))
    }

    @Test
    fun acceptsHttpEndpoint() {
        val profile = McpServerProfile(
            id = "custom-server",
            name = "Custom server",
            endpoint = "https://example.com/mcp",
            enabled = true
        )
        assertTrue(isValidMcpServerProfile(profile))
    }
}
