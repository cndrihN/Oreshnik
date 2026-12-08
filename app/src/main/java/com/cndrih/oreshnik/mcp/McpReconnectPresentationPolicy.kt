package com.cndrih.oreshnik.mcp

/**
 * Startup restores saved MCP sessions for tool availability, not to navigate the user.
 * Automatic reconnect results must never replace the current screen or show connection dialogs.
 */
internal object McpReconnectPresentationPolicy {
    fun shouldPresentConnectionUi(automaticReconnect: Boolean): Boolean = !automaticReconnect
}
