package com.cndrih.oreshnik.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpRegistryEntryTest {
    private fun entry(name: String = "io.example/weather") = McpRegistryEntry(
        serverName = name,
        title = "Weather",
        description = "Weather forecast tools",
        version = "1.0.0",
        endpoint = "https://mcp.example.com/mcp",
        websiteUrl = "https://example.com",
        repositoryUrl = "https://github.com/example/weather",
        iconUrl = "https://example.com/icon.png",
        category = "Travel",
        publishedAt = "2026-11-30T10:00:00Z",
        interactive = false
    )

    @Test
    fun registryProfilesHaveStableIds() {
        assertEquals(entry().profileId, entry().profileId)
        assertNotEquals(entry().profileId, entry("io.example/calendar").profileId)
        assertTrue(entry().profileId.startsWith("registry-"))
    }

    @Test
    fun registryEntryRoundTripsThroughJson() {
        val restored = McpRegistryEntry.fromJson(entry().toJson())
        assertEquals(entry(), restored)
    }

    @Test
    fun registryEntryCreatesDisabledApprovalRequiredProfile() {
        val profile = entry().toProfile()
        assertEquals(entry().profileId, profile.id)
        assertEquals(entry().endpoint, profile.endpoint)
        assertEquals("streamable_http", profile.transport)
        assertEquals(false, profile.enabled)
        assertEquals(true, profile.requiresApproval)
    }
}
