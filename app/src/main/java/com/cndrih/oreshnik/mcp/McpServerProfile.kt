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
