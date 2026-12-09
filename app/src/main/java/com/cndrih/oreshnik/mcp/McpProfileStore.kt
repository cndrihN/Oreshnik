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
     * Seed curated connector profiles once per catalog version. A profile is not an account:
     * this method never creates account rows, default identities, auth tokens or credentials.
     * A user-deleted profile is not recreated after the versioned seed has completed.
     */
    @Synchronized fun seedDefaults() {
        if (!prefs.getBoolean(KEY_PRECONFIGURED_CATALOG_V2_SEEDED, false)) {
            val current = list()
            val knownIds = current.map { it.id }.toHashSet()
            val additions = McpPreconfiguredCatalog.profiles().filterNot { it.id in knownIds }
            val shouldSeedLegacyFlowbyte = !prefs.getBoolean(KEY_FLOWBYTE_DEFAULT_SEEDED, false)
            val flowbyte = flowbyteDefaultMcpProfile().takeIf { profile ->
                shouldSeedLegacyFlowbyte && profile.id !in knownIds
            }
            persist(current + listOfNotNull(flowbyte) + additions)
            prefs.edit()
                .putBoolean(KEY_SEEDED, true)
                .putBoolean(KEY_FLOWBYTE_DEFAULT_SEEDED, true)
                .putBoolean(KEY_PRECONFIGURED_CATALOG_V2_SEEDED, true)
                .apply()
        }

        // Add GitHub to existing installations without re-seeding the full catalog,
        // which could restore other connectors a user intentionally deleted.
        if (!prefs.getBoolean(KEY_GITHUB_REMOTE_SEEDED, false)) {
            val current = list()
            val github = McpPreconfiguredCatalog.get("default-github")?.profile
            if (github != null && current.none { it.id == github.id }) {
                persist(current + github)
            }
            prefs.edit().putBoolean(KEY_GITHUB_REMOTE_SEEDED, true).apply()
        }

        // Add Kaggle to existing installations without re-seeding the full catalog.
        if (!prefs.getBoolean(KEY_KAGGLE_MCP_SEEDED, false)) {
            val current = list()
            val kaggle = McpPreconfiguredCatalog.get("default-kaggle")?.profile
            if (kaggle != null && current.none { it.id == kaggle.id }) {
                persist(current + kaggle)
            }
            prefs.edit().putBoolean(KEY_KAGGLE_MCP_SEEDED, true).apply()
        }
    }

    fun sessionId(id: String): String? = prefs.getString("session_$id", null)
    fun saveSession(id: String, sessionId: String?) { prefs.edit().putString("session_$id", sessionId).apply() }
    fun clearSession(id: String) { prefs.edit().remove("session_$id").apply() }

    @Synchronized fun save(profile: McpServerProfile) {
        require(isValidMcpServerProfile(profile)) { "Invalid MCP profile: configure an HTTP(S) endpoint before enabling it" }
        persist(list().filterNot { it.id == profile.id } + profile)
    }

    @Synchronized fun replaceAll(profiles: List<McpServerProfile>) {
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
    @Synchronized fun delete(id: String) { persist(list().filterNot { it.id == id }); clearSession(id) }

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
        private const val KEY_PRECONFIGURED_CATALOG_V2_SEEDED = "preconfigured_mcp_catalog_v2_seeded"
        private const val KEY_GITHUB_REMOTE_SEEDED = "github_remote_catalog_seeded_v1"
        private const val KEY_KAGGLE_MCP_SEEDED = "kaggle_mcp_catalog_seeded_v1"
    }
}
