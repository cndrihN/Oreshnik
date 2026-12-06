package com.cndrih.oreshnik.tools

import com.cndrih.oreshnik.mcp.McpServerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpProfileLookupTest {
    private val profiles = listOf(
        McpServerProfile(
            id = "builtin-flowbite-mcp",
            name = "Flowbite MCP",
            endpoint = "",
            enabled = false
        ),
        McpServerProfile(
            id = "default-github",
            name = "GitHub",
            endpoint = "https://api.githubcopilot.com/mcp/",
            enabled = false
        )
    )

    @Test
    fun nameFieldCanResolveTheStableProfileId() {
        assertEquals(
            "builtin-flowbite-mcp",
            findMcpProfileMatch(profiles, profileId = "", nameOrId = "builtin-flowbite-mcp")?.id
        )
    }

    @Test
    fun lookupIsCaseInsensitiveAndTrimsWhitespace() {
        assertEquals(
            "builtin-flowbite-mcp",
            findMcpProfileMatch(profiles, profileId = "", nameOrId = "  FLOWBITE MCP  ")?.id
        )
        assertEquals(
            "builtin-flowbite-mcp",
            findMcpProfileMatch(profiles, profileId = " BUILTIN-FLOWBITE-MCP ", nameOrId = "")?.id
        )
    }

    @Test
    fun missingProfileStillReturnsNull() {
        assertNull(findMcpProfileMatch(profiles, profileId = "", nameOrId = "not-present"))
    }
}
