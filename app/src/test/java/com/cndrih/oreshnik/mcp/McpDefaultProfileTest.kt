package com.cndrih.oreshnik.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpDefaultProfileTest {
    @Test
    fun flowbyteIsSeededAsDisabledServerProfileOnly() {
        val profile = flowbyteDefaultMcpProfile()

        assertEquals("builtin-flowbyte-agentshell", profile.id)
        assertEquals("Flowbyte AgentShell", profile.name)
        assertEquals(
            "https://flowbyte.com/wp-json/agentshell-mcp/v1/mcp",
            profile.endpoint
        )
        assertFalse(profile.enabled)
        assertTrue(profile.requiresApproval)
    }

    @Test
    fun staticAndMarketplaceProfilesDoNotReceiveAutomaticDefaultAccounts() {
        val profiles = listOf(
            flowbyteDefaultMcpProfile(),
            McpServerProfile(
                id = "builtin-static-example",
                name = "Static Example",
                endpoint = "https://static.example.test/mcp",
                enabled = false
            ),
            McpServerProfile(
                id = "registry-marketplace-example",
                name = "Marketplace Example",
                endpoint = "https://marketplace.example.test/mcp",
                enabled = false
            )
        )

        val accounts = migrateLegacyMcpAccountList(
            existingAccounts = emptyList(),
            profiles = profiles,
            hasLegacyCredentials = { false }
        )

        assertTrue(accounts.isEmpty())
    }

    @Test
    fun flowbyteDefaultProfileDoesNotCreateAnyDefaultAccountOrCredential() {
        val profile = flowbyteDefaultMcpProfile()
        val accounts = migrateLegacyMcpAccountList(
            existingAccounts = emptyList(),
            profiles = listOf(profile),
            hasLegacyCredentials = { false }
        )

        assertTrue(accounts.isEmpty())
    }
}
