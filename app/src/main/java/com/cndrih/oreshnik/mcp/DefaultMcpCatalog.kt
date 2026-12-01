package com.cndrih.oreshnik.mcp

/**
 * Compatibility shim for profiles created by earlier Oreshnik builds.
 *
 * Marketplace entries are fetched at runtime from the official MCP Registry. No provider
 * catalog is shipped or seeded in the APK.
 */
@Deprecated("MCP marketplace entries are discovered from the live registry.")
object DefaultMcpCatalog {
    data class Entry(val profile: McpServerProfile, val info: McpConnectorInfo)

    val entries: List<Entry> = emptyList()

    fun infoFor(profileId: String): McpConnectorInfo? = null
}

data class McpConnectorInfo(
    val author: String,
    val category: String,
    val signIn: String,
    val docsUrl: String,
    val note: String? = null,
    val description: String = "",
    val supportUrl: String? = null,
    val privacyUrl: String? = null
)
