package com.cndrih.oreshnik.mcp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Flowbyte AgentShell is seeded as a connector profile only. Authentication is user-supplied
 * per account; the profile itself must never manufacture an account or credentials.
 */
internal fun flowbyteDefaultMcpProfile(): McpServerProfile = McpServerProfile(
    id = "builtin-flowbyte-agentshell",
    name = "Flowbyte AgentShell",
    endpoint = "https://flowbyte.com/wp-json/agentshell-mcp/v1/mcp",
    transport = "streamable_http",
    enabled = false,
    requiresApproval = true,
    protocolVersion = "2025-03-26"
)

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
     * Seed only the explicitly curated Flowbyte AgentShell server profile.
     * Profiles are not accounts: no login, default identity, or credential is created here.
     * Other static/marketplace MCPs remain user-added and start with an empty Accounts section.
     */
    @Synchronized fun seedDefaults() {
        // A versioned one-time seed ensures existing installs receive Flowbyte even when
        // the older defaults flag is already set. Later user deletion remains respected.
        if (prefs.getBoolean(KEY_FLOWBYTE_DEFAULT_SEEDED, false)) return
        val flowbyteId = "builtin-flowbyte-agentshell"
        val current = list()
        if (current.none { it.id == flowbyteId }) {
            persist(current + flowbyteDefaultMcpProfile())
        }
        prefs.edit()
            .putBoolean(KEY_SEEDED, true)
            .putBoolean(KEY_FLOWBYTE_DEFAULT_SEEDED, true)
            .apply()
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

    companion object {
        private const val KEY_PROFILES = "profiles_json"
        private const val KEY_SEEDED = "defaults_seeded_v1"
        private const val KEY_FLOWBYTE_DEFAULT_SEEDED = "flowbyte_default_seeded_v1"
    }
}
