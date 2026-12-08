package com.cndrih.oreshnik.mcp

import android.content.Context
import android.util.Base64

/**
 * Per-account remote-tool access policy.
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
        return normalize(prefs.getString(defaultKey(serverId), NEEDS_APPROVAL))
    }

    /**
     * An Always-Allow decision is valid only for the exact advertised definition the user approved.
     * If the server changes a name, description or schema, the effective policy falls back to ASK.
     */
    fun access(serverId: String, tool: McpRemoteTool): String {
        val policy = access(serverId, tool.name)
        if (policy != ALWAYS_ALLOW) return policy
        val approvedFingerprint = prefs.getString(fingerprintKey(serverId, tool.name), null)
        return if (approvedFingerprint == fingerprint(tool)) ALWAYS_ALLOW else NEEDS_APPROVAL
    }

    fun fingerprint(tool: McpRemoteTool): String {
        val definition = tool.name + "\u0000" + tool.description + "\u0000" + tool.inputSchema.toString()
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(definition.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun setDefaultAccess(serverId: String, access: String) {
        prefs.edit().putString(defaultKey(serverId), normalize(access)).apply()
    }

    fun setToolAccess(serverId: String, toolName: String, access: String, definitionFingerprint: String? = null) {
        require(toolName.isNotBlank()) { "Tool name cannot be blank" }
        val editor = prefs.edit().putString(toolKey(serverId, toolName), normalize(access))
        if (normalize(access) == ALWAYS_ALLOW && !definitionFingerprint.isNullOrBlank()) {
            editor.putString(fingerprintKey(serverId, toolName), definitionFingerprint)
        } else {
            editor.remove(fingerprintKey(serverId, toolName))
        }
        editor.apply()
    }

    fun setToolAccess(serverId: String, tool: McpRemoteTool, access: String) =
        setToolAccess(serverId, tool.name, access, fingerprint(tool))

    /** Update the default for present and future tools, clearing any previous per-tool overrides. */
    fun setAll(serverId: String, access: String, currentTools: List<McpRemoteTool> = emptyList()) {
        val prefix = toolPrefix(serverId)
        val fingerprintPrefix = fingerprintPrefix(serverId)
        val normalized = normalize(access)
        // A blanket Always-Allow must not apply to future or modified remote tool definitions.
        // Pin it to the definitions visible when the user made this choice.
        val editor = prefs.edit().putString(
            defaultKey(serverId),
            if (normalized == ALWAYS_ALLOW) NEEDS_APPROVAL else normalized
        )
        prefs.all.keys.filter { it.startsWith(prefix) || it.startsWith(fingerprintPrefix) }
            .forEach { editor.remove(it) }
        if (normalized == ALWAYS_ALLOW) {
            currentTools.forEach { tool ->
                editor.putString(toolKey(serverId, tool.name), ALWAYS_ALLOW)
                editor.putString(fingerprintKey(serverId, tool.name), fingerprint(tool))
            }
        }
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
        val oldFingerprintPrefix = fingerprintPrefix(fromServerId)
        val newFingerprintPrefix = fingerprintPrefix(toAccountId)
        prefs.all.forEach { (key, value) ->
            if (key.startsWith(oldPrefix) && value is String) {
                val encodedTool = key.removePrefix(oldPrefix)
                editor.putString(newPrefix + encodedTool, normalize(value))
            } else if (key.startsWith(oldFingerprintPrefix) && value is String) {
                editor.putString(newFingerprintPrefix + key.removePrefix(oldFingerprintPrefix), value)
            }
        }
        editor.putBoolean(marker, true).apply()
    }

    fun clearServer(serverId: String) {
        val prefix = toolPrefix(serverId)
        val editor = prefs.edit().remove(defaultKey(serverId))
        prefs.all.keys.filter { it.startsWith(prefix) || it.startsWith(fingerprintPrefix(serverId)) }
            .forEach { editor.remove(it) }
        editor.apply()
    }

    fun summary(serverId: String, toolNames: List<String>): String {
        if (toolNames.isEmpty()) return label(defaultAccess(serverId))
        val values = toolNames.map { access(serverId, it) }.distinct()
        return if (values.size == 1) label(values.single()) else "Custom"
    }

    fun summaryTools(serverId: String, tools: List<McpRemoteTool>): String {
        if (tools.isEmpty()) return label(defaultAccess(serverId))
        val values = tools.map { access(serverId, it) }.distinct()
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
    private fun fingerprintPrefix(serverId: String) = "fingerprint_${serverToken(serverId)}_"
    private fun fingerprintKey(serverId: String, toolName: String) = fingerprintPrefix(serverId) + toolToken(toolName)

    companion object {
        const val ALWAYS_ALLOW = "always"
        const val NEEDS_APPROVAL = "ask"
        const val BLOCKED = "blocked"
        private const val KEY_DISCOVERY_ENABLED = "connector_discovery_enabled"

        /**
         * BLOCKED is denied by the caller before this prompt policy is consulted and can never
         * be overridden by Unrestricted. Otherwise, Unrestricted means no Oreshnik in-app
         * confirmation for enabled connected tools, including sensitive calls. Android OS
         * authorization and remote-server authorization remain outside this policy.
         */
        fun requiresConfirmation(
            access: String,
            askEveryCall: Boolean,
            unrestricted: Boolean,
            highRisk: Boolean
        ): Boolean {
            if (access == BLOCKED) return false
            if (unrestricted) return false
            if (highRisk) return true
            if (askEveryCall) return true
            return access != ALWAYS_ALLOW
        }
    }
}
