package com.cndrih.oreshnik.mcp

import android.content.Context
import org.json.JSONObject

/** Keeps registry-published details for profiles added from the live marketplace. */
class McpMarketplaceMetadataStore(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_marketplace_metadata_v1", Context.MODE_PRIVATE)

    fun save(entry: McpRegistryEntry) {
        prefs.edit().putString(entry.profileId, entry.toJson().toString()).apply()
    }

    fun get(profileId: String): McpRegistryEntry? = runCatching {
        val raw = prefs.getString(profileId, null) ?: return null
        McpRegistryEntry.fromJson(JSONObject(raw))
    }.getOrNull()

    fun remove(profileId: String) {
        prefs.edit().remove(profileId).apply()
    }
}
