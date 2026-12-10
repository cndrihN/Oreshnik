package com.cndrih.oreshnik.agents

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class AgentProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("agent_profiles", Context.MODE_PRIVATE)
    fun list(): List<AgentProfile> {
        val profiles = runCatching {
            val array = JSONArray(prefs.getString("profiles_json", "[]"))
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                AgentProfile(item.getString("id"), item.getString("name"), item.optString("description"),
                    item.optString("systemPrompt", "You are a helpful AI assistant."), item.optString("model"),
                    item.optString("reasoningEffort", "inherit"), readSet(item.optJSONArray("skillIds")),
                    readSet(item.optJSONArray("toolIds")) + "workspace_command", item.optLong("updatedAt"))
            }
        }.getOrDefault(emptyList())
        var upgraded = profiles
        if (!prefs.getBoolean("local_context_tools_migrated_v1", false)) {
            upgraded = upgraded.map { it.copy(toolIds = it.toolIds + setOf("location_context", "calendar_read")) }
            if (upgraded.isNotEmpty()) persist(upgraded)
            prefs.edit().putBoolean("local_context_tools_migrated_v1", true).apply()
        }
        if (!prefs.getBoolean("traffic_capture_tool_migrated_v1", false)) {
            upgraded = upgraded.map { it.copy(toolIds = it.toolIds + "traffic_capture") }
            if (upgraded.isNotEmpty()) persist(upgraded)
            prefs.edit().putBoolean("traffic_capture_tool_migrated_v1", true).apply()
        }
        if (!prefs.getBoolean("android_layout_preview_tool_migrated_v1", false)) {
            upgraded = upgraded.map { it.copy(toolIds = it.toolIds + "android_layout_preview") }
            if (upgraded.isNotEmpty()) persist(upgraded)
            prefs.edit().putBoolean("android_layout_preview_tool_migrated_v1", true).apply()
        }
        if (!prefs.getBoolean("chat_attachment_files_tool_migrated_v1", false)) {
            upgraded = upgraded.map { it.copy(toolIds = it.toolIds + "chat_attachment_files") }
            if (upgraded.isNotEmpty()) persist(upgraded)
            prefs.edit().putBoolean("chat_attachment_files_tool_migrated_v1", true).apply()
        }
        if (!prefs.getBoolean("agent_crud_tools_migrated_v1", false)) {
            upgraded = upgraded.map { it.copy(toolIds = it.toolIds + setOf("mcp_profile_manager", "skill_manager")) }
            if (upgraded.isNotEmpty()) persist(upgraded)
            prefs.edit().putBoolean("agent_crud_tools_migrated_v1", true).apply()
        }
        if (!prefs.getBoolean("agent_swarm_tool_migrated_v1", false)) {
            // Preserve intentionally restricted custom profiles. Only profiles that previously
            // exposed the complete built-in tool set inherit the new delegation-only tool.
            val previousBuiltInTools = AgentProfile("migration", "Migration").toolIds - "agent_swarm"
            upgraded = upgraded.map { profile ->
                if (previousBuiltInTools.all { it in profile.toolIds }) {
                    profile.copy(toolIds = profile.toolIds + "agent_swarm")
                } else {
                    profile
                }
            }
            if (upgraded.isNotEmpty()) persist(upgraded)
            prefs.edit().putBoolean("agent_swarm_tool_migrated_v1", true).apply()
        }
        if (!prefs.getBoolean("workspace_tool_install_tool_migrated_v1", false)) {
            // Preserve intentionally restricted custom profiles. Full built-in profiles inherit
            // the installer, but every actual binary download still requires user approval.
            val previousBuiltInTools = AgentProfile("migration", "Migration").toolIds -
                setOf("agent_swarm", "workspace_tool_install")
            upgraded = upgraded.map { profile ->
                if (previousBuiltInTools.all { it in profile.toolIds }) {
                    profile.copy(toolIds = profile.toolIds + "workspace_tool_install")
                } else profile
            }
            if (upgraded.isNotEmpty()) persist(upgraded)
            prefs.edit().putBoolean("workspace_tool_install_tool_migrated_v1", true).apply()
        }
        return upgraded
    }
    fun get(id: String): AgentProfile? = list().firstOrNull { it.id == id }
    fun active(): AgentProfile {
        val profiles = list()
        val selected = prefs.getString("active_profile_id", null)
        return profiles.firstOrNull { it.id == selected } ?: profiles.firstOrNull()
            ?: AgentProfile("general", "General assistant").also { save(it); setActive(it.id) }
    }
    fun setActive(id: String) {
        require(list().any { it.id == id }) { "Agent profile not found" }
        prefs.edit().putString("active_profile_id", id).apply()
    }
    fun save(profile: AgentProfile) = persist(list().filterNot { it.id == profile.id } + profile.copy(updatedAt = System.currentTimeMillis()))
    fun delete(id: String) {
        val remaining = list().filterNot { it.id == id }
        persist(remaining)
        if (prefs.getString("active_profile_id", null) == id) {
            prefs.edit().remove("active_profile_id").apply()
            if (remaining.isNotEmpty()) setActive(remaining.first().id)
        }
    }
    private fun persist(profiles: List<AgentProfile>) {
        val array = JSONArray()
        profiles.forEach { p -> array.put(JSONObject().put("id", p.id).put("name", p.name)
            .put("description", p.description).put("systemPrompt", p.systemPrompt).put("model", p.model)
            .put("reasoningEffort", p.reasoningEffort).put("skillIds", JSONArray(p.skillIds.toList()))
            .put("toolIds", JSONArray(p.toolIds.toList())).put("updatedAt", p.updatedAt)) }
        prefs.edit().putString("profiles_json", array.toString()).apply()
    }
    private fun readSet(array: JSONArray?): Set<String> = if (array == null) emptySet()
        else (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }.toSet()
}
