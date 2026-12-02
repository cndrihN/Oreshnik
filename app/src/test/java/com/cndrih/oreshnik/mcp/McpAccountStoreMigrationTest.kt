package com.cndrih.oreshnik.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpAccountStoreMigrationTest {
    private val figma = McpServerProfile(
        id = "figma",
        name = "Figma",
        endpoint = "https://mcp.figma.com/mcp"
    )
    private val composio = McpServerProfile(
        id = "composio",
        name = "Composio",
        endpoint = "https://connect.composio.dev/mcp"
    )

    @Test
    fun freshMarketplaceProfilesDoNotReceivePlaceholderAccounts() {
        val result = migrateLegacyMcpAccountList(
            existingAccounts = emptyList(),
            profiles = listOf(figma, composio),
            hasLegacyCredentials = { false }
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun onlyProfilesWithRealLegacyCredentialsAreMigrated() {
        val result = migrateLegacyMcpAccountList(
            existingAccounts = emptyList(),
            profiles = listOf(figma, composio),
            hasLegacyCredentials = { it == "composio" }
        )

        assertEquals(listOf("legacy-composio"), result.map { it.id })
        assertTrue(result.single().isDefault)
    }

    @Test
    fun migrationDoesNotReplaceAnExistingManualDefaultAccount() {
        val manual = McpAccount(
            id = "user-account",
            connectorId = "composio",
            alias = "Casper Ndrih",
            isDefault = true
        )

        val result = migrateLegacyMcpAccountList(
            existingAccounts = listOf(manual),
            profiles = listOf(composio),
            hasLegacyCredentials = { true }
        )

        assertEquals(listOf("user-account", "legacy-composio"), result.map { it.id })
        assertTrue(result.first().isDefault)
        assertFalse(result.last().isDefault)
    }

    @Test
    fun prunesOnlyFailedAccountsWithoutCredentials() {
        val failed = McpAccount(
            id = "failed",
            connectorId = "figma",
            alias = "Figma",
            status = McpAccount.Status.ERROR
        )
        val connectedBearer = McpAccount(
            id = "connected",
            connectorId = "composio",
            alias = "Casper Ndrih",
            status = McpAccount.Status.ERROR
        )
        val noAuth = McpAccount(
            id = "public",
            connectorId = "public",
            alias = "Public",
            status = McpAccount.Status.ERROR,
            authMode = "none"
        )

        val result = pruneFailedMcpAccountList(listOf(failed, connectedBearer, noAuth)) {
            it.id == "connected"
        }

        assertEquals(listOf("connected", "public"), result.map { it.id })
    }

    @Test
    fun oldEmptyLegacyPlaceholdersAreRemovedButRealMigratedAccountsRemain() {
        val emptyPlaceholder = McpAccount(
            id = "legacy-figma",
            connectorId = "figma",
            alias = "Figma"
        )
        val migratedCredentialAccount = McpAccount(
            id = "legacy-composio",
            connectorId = "composio",
            alias = "Composio",
            isDefault = true
        )

        val result = migrateLegacyMcpAccountList(
            existingAccounts = listOf(emptyPlaceholder, migratedCredentialAccount),
            profiles = listOf(figma, composio),
            hasLegacyCredentials = { it == "composio" }
        )

        assertEquals(listOf("legacy-composio"), result.map { it.id })
    }
}
