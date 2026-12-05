package com.cndrih.oreshnik.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpPreconfiguredCatalogTest {
    @Test
    fun containsAllRequestedProviders() {
        val ids = McpPreconfiguredCatalog.definitions.map { it.profile.id }.toSet()
        assertEquals(
            setOf(
                "default-kaggle",
                "default-github",
                "builtin-vercel",
                "builtin-flowbite-mcp",
                "default-figma",
                "default-gdrive",
                "default-gmail",
                "builtin-youtube-mcp",
                "default-dropbox"
            ),
            ids
        )
    }

    @Test
    fun kaggleConnectorUsesHostedMcpAndPersonalTokenInstructions() {
        val definition = McpPreconfiguredCatalog.get("default-kaggle")
        assertNotNull(definition)
        assertEquals("https://www.kaggle.com/mcp", definition!!.profile.endpoint)
        assertEquals("Data & analytics", definition.category)
        assertTrue(definition.docsUrl == "https://www.kaggle.com/docs/mcp")
        assertTrue(definition.setupNote.contains("KGAT"))
        assertTrue(definition.setupNote.contains("Generate New Token"))
        assertTrue(definition.authenticationNote!!.contains("notebook"))
        assertFalse(definition.profile.enabled)
        assertTrue(definition.profile.requiresApproval)
    }
    @Test
    fun githubRemoteConnectorUsesHostedOAuthDocumentation() {
        val definition = McpPreconfiguredCatalog.get("default-github")
        assertNotNull(definition)
        assertEquals("https://api.githubcopilot.com/mcp/", definition!!.profile.endpoint)
        assertTrue(definition.docsUrl.contains("github-mcp-server"))
        assertTrue(definition.setupNote.contains("client ID"))
        assertTrue(definition.setupNote.contains("client secret"))
        assertTrue(definition.authenticationNote!!.contains("local stdio server"))
        assertFalse(definition.profile.enabled)
        assertTrue(definition.profile.requiresApproval)
    }
    @Test
    fun googleWorkspaceEntriesMatchCurrentMcpScopesAndSetup() {
        val drive = McpPreconfiguredCatalog.get("default-gdrive")!!
        assertEquals("https://drivemcp.googleapis.com/mcp/v1", drive.profile.endpoint)
        assertTrue(drive.setupNote.contains("drivemcp.googleapis.com"))
        assertTrue(drive.setupNote.contains("Android OAuth client"))
        assertTrue(drive.setupNote.contains("AI-powered agent"))
        assertTrue(drive.authenticationNote!!.contains("drive.readonly"))
        assertTrue(drive.authenticationNote!!.contains("drive.file"))

        val gmail = McpPreconfiguredCatalog.get("default-gmail")!!
        assertEquals("https://gmailmcp.googleapis.com/mcp/v1", gmail.profile.endpoint)
        assertTrue(gmail.setupNote.contains("gmailmcp.googleapis.com/mcp/v1self"))
        assertTrue(gmail.authenticationNote!!.contains("gmail.readonly"))
        assertTrue(gmail.authenticationNote!!.contains("gmail.compose"))
        assertTrue(gmail.authenticationNote!!.contains("gmail.modify"))
        assertTrue(gmail.authenticationNote!!.contains("gmail.settings.basic"))
    }
    @Test
    fun allSeedProfilesAreDisabledAndRequireToolApproval() {
        McpPreconfiguredCatalog.profiles().forEach { profile ->
            assertFalse(profile.enabled)
            assertTrue(profile.requiresApproval)
            assertEquals("streamable_http", profile.transport)
            assertTrue(isValidMcpServerProfile(profile))
        }
    }

    @Test
    fun hostedProvidersHaveOfficialHttpsEndpoints() {
        val expected = mapOf(
            "default-kaggle" to "https://www.kaggle.com/mcp",
            "default-github" to "https://api.githubcopilot.com/mcp/",
            "builtin-vercel" to "https://mcp.vercel.com",
            "default-figma" to "https://mcp.figma.com/mcp",
            "default-gdrive" to "https://drivemcp.googleapis.com/mcp/v1",
            "default-gmail" to "https://gmailmcp.googleapis.com/mcp/v1",
            "default-dropbox" to "https://mcp.dropbox.com/mcp"
        )
        expected.forEach { (id, endpoint) ->
            assertEquals(endpoint, McpPreconfiguredCatalog.get(id)?.profile?.endpoint)
        }
    }

    @Test
    fun localProjectsRemainUnconfiguredUntilUserHostsThem() {
        listOf("builtin-flowbite-mcp", "builtin-youtube-mcp").forEach { id ->
            val profile = McpPreconfiguredCatalog.get(id)?.profile
            assertNotNull(profile)
            assertEquals("", profile!!.endpoint)
            assertFalse(profile.enabled)
            assertTrue(isValidMcpServerProfile(profile))
            assertFalse(isValidMcpServerProfile(profile.copy(enabled = true)))
        }
    }

    @Test
    fun restrictedHostedProvidersExplainClientApproval() {
        listOf("builtin-vercel", "default-figma", "default-dropbox").forEach { id ->
            val definition = McpPreconfiguredCatalog.get(id)
            assertNotNull(definition?.authenticationNote)
            assertTrue(definition!!.authenticationNote!!.contains("Oreshnik") ||
                definition.authenticationNote!!.contains("trusted", ignoreCase = true))
        }
    }

    @Test
    fun eachEntryHasAnOfficialSetupGuide() {
        McpPreconfiguredCatalog.definitions.forEach { definition ->
            assertTrue(definition.docsUrl.startsWith("https://"))
            assertTrue(definition.description.isNotBlank())
            assertTrue(definition.setupNote.isNotBlank())
        }
    }
}
