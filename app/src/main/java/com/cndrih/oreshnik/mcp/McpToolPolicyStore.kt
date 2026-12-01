package com.cndrih.oreshnik.mcp

import android.content.Context
import android.util.Base64

/**
 * Per-connector remote-tool access policy.
 * ASK is the safe default; BLOCKED is filtered from model tool definitions and rechecked at execution.
 */
class McpToolPolicyStore(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_tool_policies", Context.MODE_PRIVATE)

    fun discoveryEnabled(): Boolean = prefs.getBoolean(KEY_DISCOVERY_ENABLED, true)

    fun setDiscoveryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DISCOVERY_ENABLED, enabled).apply()
    }

    fun defaultAccess(serverId: String): String =
        normalize(prefs.getString(defaultKey(serverId), NEEDS_APPROVAL))

    fun access(serverId: String, toolName: String): String {
        val explicit = prefs.getString(toolKey(serverId, toolName), null)
        if (explicit != null) return normalize(explicit)
        // Read-only verbs are allowed by default unless the user explicitly set a connector default.
        val configuredDefault = prefs.getString(defaultKey(serverId), null)
        if (configuredDefault != null) return normalize(configuredDefault)
        return if (isConservativelyReadOnly(toolName)) ALWAYS_ALLOW else NEEDS_APPROVAL
    }

    private fun isConservativelyReadOnly(toolName: String): Boolean {
        val words = toolName.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        val first = words.firstOrNull() ?: return false
        val readVerbs = setOf("get", "list", "read", "search", "find", "fetch", "query", "describe",
            "retrieve", "inspect", "status", "whoami", "profile", "count", "check", "show")
        val mutatingVerbs = setOf("create", "update", "set", "add", "edit", "patch", "post", "put",
            "delete", "remove", "send", "forward", "invite", "share", "upload", "write", "modify",
            "append", "move", "copy", "trash", "archive", "publish", "revoke", "transfer")
        return first in readVerbs && words.none { it in mutatingVerbs }
    }

    fun setDefaultAccess(serverId: String, access: String) {
        prefs.edit().putString(defaultKey(serverId), normalize(access)).apply()
    }

    fun setToolAccess(serverId: String, toolName: String, access: String) {
        require(toolName.isNotBlank()) { "Tool name cannot be blank" }
        prefs.edit().putString(toolKey(serverId, toolName), normalize(access)).apply()
    }

    /** Update the default for present and future tools, clearing any previous per-tool overrides. */
    fun setAll(serverId: String, access: String) {
        val prefix = toolPrefix(serverId)
        val editor = prefs.edit().putString(defaultKey(serverId), normalize(access))
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
        editor.apply()
    }

    /** Copy legacy connector-wide choices to its first account during one-time migration. */
    fun copyPolicies(fromServerId: String, toAccountId: String) {
        if (fromServerId == toAccountId) return
        val marker = "migrated_policy_" + serverToken(toAccountId)
        if (prefs.getBoolean(marker, false)) return
        val editor = prefs.edit()
        prefs.getString(defaultKey(fromServerId), null)?.let { editor.putString(defaultKey(toAccountId), normalize(it)) }
        val oldPrefix = toolPrefix(fromServerId)
        val newPrefix = toolPrefix(toAccountId)
        prefs.all.forEach { (key, value) ->
            if (key.startsWith(oldPrefix) && value is String) {
                val encodedTool = key.removePrefix(oldPrefix)
                editor.putString(newPrefix + encodedTool, normalize(value))
            }
        }
        editor.putBoolean(marker, true).apply()
    }

    fun clearServer(serverId: String) {
        val prefix = toolPrefix(serverId)
        val editor = prefs.edit().remove(defaultKey(serverId))
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
        editor.apply()
    }

    fun summary(serverId: String, toolNames: List<String>): String {
        if (toolNames.isEmpty()) return label(defaultAccess(serverId))
        val values = toolNames.map { access(serverId, it) }.distinct()
        return if (values.size == 1) label(values.single()) else "Custom"
    }

    fun label(access: String): String = when (normalize(access)) {
        ALWAYS_ALLOW -> "Always allow"
        BLOCKED -> "Blocked"
        else -> "Needs approval"
    }

    private fun normalize(value: String?): String = when (value) {
        ALWAYS_ALLOW -> ALWAYS_ALLOW
        BLOCKED -> BLOCKED
        else -> NEEDS_APPROVAL
    }

    private fun serverToken(serverId: String): String =
        Base64.encodeToString(serverId.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun toolToken(toolName: String): String =
        Base64.encodeToString(toolName.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun defaultKey(serverId: String) = "default_${serverToken(serverId)}"
    private fun toolPrefix(serverId: String) = "tool_${serverToken(serverId)}_"
    private fun toolKey(serverId: String, toolName: String) = toolPrefix(serverId) + toolToken(toolName)

    companion object {
        const val ALWAYS_ALLOW = "always"
        const val NEEDS_APPROVAL = "ask"
        const val BLOCKED = "blocked"
        private const val KEY_DISCOVERY_ENABLED = "connector_discovery_enabled"
    }
}
