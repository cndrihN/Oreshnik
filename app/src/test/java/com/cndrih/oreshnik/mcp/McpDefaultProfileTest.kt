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
