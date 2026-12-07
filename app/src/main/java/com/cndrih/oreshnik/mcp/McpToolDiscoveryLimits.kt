package com.cndrih.oreshnik.mcp

/**
 * Resource bounds for MCP tools/list discovery.
 *
 * Large hosted developer servers can legitimately expose several hundred tools. Keep hard
 * limits on pages, individual schemas, aggregate schema memory and cursors without rejecting
 * servers merely because they exceed the former 256-tool ceiling.
 */
internal object McpToolDiscoveryLimits {
    const val MAX_TOOL_PAGES = 64
    const val MAX_DISCOVERED_TOOLS = 1_024
    const val MAX_SCHEMA_BYTES = 32 * 1024
    const val MAX_TOTAL_SCHEMA_BYTES = 2 * 1024 * 1024
    const val MAX_CURSOR_CHARS = 1_024

    fun requirePage(pageCount: Int) {
        check(pageCount in 1..MAX_TOOL_PAGES) {
            "MCP server exceeded the $MAX_TOOL_PAGES-page tools/list safety limit."
        }
    }

    fun requireToolCapacity(currentToolCount: Int) {
        check(currentToolCount < MAX_DISCOVERED_TOOLS) {
            "MCP server exceeded the $MAX_DISCOVERED_TOOLS-tool discovery safety limit."
        }
    }

    fun addSchemaBytes(currentTotal: Int, schemaBytes: Int, toolName: String): Int {
        require(schemaBytes in 0..MAX_SCHEMA_BYTES) {
            "MCP tool '$toolName' has a schema larger than 32 KB."
        }
        require(currentTotal in 0..MAX_TOTAL_SCHEMA_BYTES &&
            schemaBytes <= MAX_TOTAL_SCHEMA_BYTES - currentTotal) {
            "MCP server exceeded the 2 MB total tool-schema safety limit."
        }
        return currentTotal + schemaBytes
    }

    fun requireCursor(cursor: String?) {
        require(cursor == null || cursor.length <= MAX_CURSOR_CHARS) {
            "MCP server returned an oversized tools/list cursor."
        }
    }
}
