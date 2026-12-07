package com.cndrih.oreshnik.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class McpToolDiscoveryLimitsTest {
    @Test
    fun acceptsLargeHostedToolCatalogsWithinBoundedLimit() {
        McpToolDiscoveryLimits.requirePage(3)
        McpToolDiscoveryLimits.requireToolCapacity(300)
        assertEquals(48 * 1024, McpToolDiscoveryLimits.addSchemaBytes(32 * 1024, 16 * 1024, "tool"))
        McpToolDiscoveryLimits.requireCursor("opaque-cursor")
    }

    @Test
    fun rejectsToolCatalogsBeyondTheNewHardLimit() {
        assertThrows(IllegalStateException::class.java) {
            McpToolDiscoveryLimits.requireToolCapacity(McpToolDiscoveryLimits.MAX_DISCOVERED_TOOLS)
        }
        assertThrows(IllegalStateException::class.java) {
            McpToolDiscoveryLimits.requirePage(McpToolDiscoveryLimits.MAX_TOOL_PAGES + 1)
        }
    }

    @Test
    fun retainsIndividualAggregateAndCursorBounds() {
        assertThrows(IllegalArgumentException::class.java) {
            McpToolDiscoveryLimits.addSchemaBytes(0, McpToolDiscoveryLimits.MAX_SCHEMA_BYTES + 1, "large")
        }
        assertThrows(IllegalArgumentException::class.java) {
            McpToolDiscoveryLimits.addSchemaBytes(McpToolDiscoveryLimits.MAX_TOTAL_SCHEMA_BYTES, 1, "overflow")
        }
        assertThrows(IllegalArgumentException::class.java) {
            McpToolDiscoveryLimits.requireCursor("x".repeat(McpToolDiscoveryLimits.MAX_CURSOR_CHARS + 1))
        }
    }
}
