package com.cndrih.oreshnik.mcp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Stores MCP profiles and their negotiated Streamable HTTP session identifiers. */
class McpProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_profiles", Context.MODE_PRIVATE)

    fun list(): List<McpServerProfile> = runCatching {
        val array = JSONArray(prefs.getString(KEY_PROFILES, "[]"))
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            McpServerProfile(
                id = item.getString("id"),
                name = item.getString("name"),
                endpoint = item.getString("endpoint"),
                transport = item.optString("transport", "streamable_http"),
                enabled = item.optBoolean("enabled", false),
                requiresApproval = item.optBoolean("requiresApproval", true),
                protocolVersion = item.optString("protocolVersion", "2025-03-26")
            )
        }
    }.getOrDefault(emptyList())

    /**
     * Adds the built-in connectors (GitHub, Gmail, Google Drive, LinkedIn, Composio, Dropbox, Figma) once.
     * Existing ids are never overwritten, and a server the user deletes is not brought back.
     */
    fun seedDefaults() {
        if (prefs.getBoolean(KEY_SEEDED, false)) return
        val existing = list()
        val missing = DefaultMcpCatalog.entries.map { it.profile }.filter { d -> existing.none { it.id == d.id } }
        persist(existing + missing)
        prefs.edit().putBoolean(KEY_SEEDED, true).apply()
    }

    fun sessionId(id: String): String? = prefs.getString("session_$id", null)
    fun saveSession(id: String, sessionId: String?) { prefs.edit().putString("session_$id", sessionId).apply() }
    fun clearSession(id: String) { prefs.edit().remove("session_$id").apply() }

    fun save(profile: McpServerProfile) {
        require(isValidMcpServerProfile(profile)) { "Invalid MCP profile: configure an HTTP(S) endpoint before enabling it" }
        persist(list().filterNot { it.id == profile.id } + profile)
    }

    fun replaceAll(profiles: List<McpServerProfile>) {
        require(profiles.size <= 100) { "Backup contains too many MCP profiles" }
        require(profiles.map { it.id }.distinct().size == profiles.size) { "Duplicate MCP profile IDs" }
        profiles.forEach { profile ->
            require(isValidMcpServerProfile(profile)) {
                "Invalid MCP profile: enabled servers need an HTTP(S) endpoint"
            }
        }
        persist(profiles)
        prefs.all.keys.filter { it.startsWith("session_") }.forEach { prefs.edit().remove(it).apply() }
    }
    fun delete(id: String) { persist(list().filterNot { it.id == id }); clearSession(id) }

    private fun persist(profiles: List<McpServerProfile>) {
        val array = JSONArray()
        profiles.forEach { p ->
            array.put(JSONObject().put("id", p.id).put("name", p.name).put("endpoint", p.endpoint)
                .put("transport", p.transport).put("enabled", p.enabled).put("requiresApproval", p.requiresApproval)
                .put("protocolVersion", p.protocolVersion))
        }
        prefs.edit().putString(KEY_PROFILES, array.toString()).apply()
    }

    companion object { private const val KEY_PROFILES = "profiles_json"; private const val KEY_SEEDED = "defaults_seeded_v1" }
}
