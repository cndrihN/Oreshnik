package com.cndrih.oreshnik.mcp

data class McpServerProfile(
    val id: String,
    val name: String,
    val endpoint: String,
    val transport: String = "streamable_http",
    val enabled: Boolean = false,
    val requiresApproval: Boolean = true,
    val protocolVersion: String = "2025-03-26"
)


/**
 * Disabled MCP profiles may intentionally have no endpoint while they are being configured
 * (the built-in LinkedIn entry is a placeholder because it has no hosted public endpoint).
 * An enabled profile must always use an HTTP(S) endpoint.
 */
internal fun isValidMcpServerProfile(profile: McpServerProfile): Boolean {
    val endpoint = profile.endpoint.trim()
    val validHttpEndpoint = endpoint.startsWith("https://", ignoreCase = true) ||
        endpoint.startsWith("http://", ignoreCase = true)
    return profile.id.isNotBlank() && profile.name.isNotBlank() &&
        (validHttpEndpoint || (endpoint.isEmpty() && !profile.enabled))
}
