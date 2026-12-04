package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Test

class McpProfileNameTest {
    @Test
    fun derivesProviderNameFromHostedMcpEndpoint() {
        assertEquals("Composio", suggestedMcpProfileName("https://connect.composio.dev/mcp"))
        assertEquals("Vercel", suggestedMcpProfileName("https://mcp.vercel.com"))
        assertEquals("Figma", suggestedMcpProfileName("https://mcp.figma.com/mcp"))
    }

    @Test
    fun ignoresServiceSubdomainsAndHandlesCompoundPublicSuffixes() {
        assertEquals("Example", suggestedMcpProfileName("https://api.example.co.uk/mcp"))
        assertEquals("Service", suggestedMcpProfileName("https://mcp.service.com.pg/stream"))
    }

    @Test
    fun handlesHostnamesWithoutAProviderLabel() {
        assertEquals("MCP connector", suggestedMcpProfileName("not a valid endpoint"))
    }
}
