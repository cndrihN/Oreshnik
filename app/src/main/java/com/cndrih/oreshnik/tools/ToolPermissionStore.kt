package com.cndrih.oreshnik.tools

import android.content.Context

/**
 * Per-tool allow-list plus a global in-app confirmation policy.
 * First migration preserves existing choices. Tools added in later app versions remain disabled
 * until the user explicitly enables them.
 */
class ToolPermissionStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("tool_permissions", Context.MODE_PRIVATE)
    private val lock = Any()

    fun migrateRegisteredTools(registeredIds: Collection<String>) = synchronized(lock) {
        if (prefs.getBoolean(KEY_ALLOWLIST_MIGRATED, false)) return@synchronized
        val legacyRevoked = prefs.getStringSet(KEY_REVOKED, emptySet()).orEmpty()
        val hasLegacyInstallData = appContext.getDatabasePath("ai_cn_agent.db").isFile
        val enabled = when {
            prefs.contains(KEY_ENABLED) -> prefs.getStringSet(KEY_ENABLED, emptySet()).orEmpty().intersect(registeredIds.toSet())
            prefs.contains(KEY_REVOKED) -> registeredIds.filterNot { it in legacyRevoked }.toSet()
            hasLegacyInstallData -> registeredIds.toSet()
            else -> emptySet()
        }
        check(prefs.edit()
            .putStringSet(KEY_ENABLED, enabled)
            .putBoolean(KEY_ALLOWLIST_MIGRATED, true)
            .commit()) { "Unable to migrate saved tool permissions" }
    }

    fun isGranted(toolId: String): Boolean =
        toolId.isNotBlank() && toolId in prefs.getStringSet(KEY_ENABLED, emptySet()).orEmpty()

    fun enabledToolIds(): Set<String> = prefs.getStringSet(KEY_ENABLED, emptySet()).orEmpty().toSet()

    fun grant(toolId: String) = synchronized(lock) {
        require(toolId.isNotBlank()) { "Tool ID cannot be blank" }
        val enabled = enabledToolIds().toMutableSet().apply { add(toolId) }
        check(prefs.edit().putStringSet(KEY_ENABLED, enabled).commit()) { "Unable to enable tool " + toolId }
    }

    fun revoke(toolId: String) = synchronized(lock) {
        val enabled = enabledToolIds().toMutableSet().apply { remove(toolId) }
        check(prefs.edit().putStringSet(KEY_ENABLED, enabled).commit()) { "Unable to disable tool " + toolId }
    }

    fun grantAll(registeredIds: Collection<String>) = synchronized(lock) {
        val enabled = enabledToolIds().toMutableSet().apply {
            addAll(registeredIds.filter { it.isNotBlank() })
        }
        check(prefs.edit().putStringSet(KEY_ENABLED, enabled).commit()) { "Unable to enable all registered tools" }
    }

    fun approvalMode(): Int =
        prefs.getInt(KEY_APPROVAL_MODE, MODE_SENSITIVE).coerceIn(MODE_SENSITIVE, MODE_ALLOW_ALL)

    fun setApprovalMode(mode: Int) {
        require(mode in MODE_SENSITIVE..MODE_ALLOW_ALL) { "Unknown tool approval mode" }
        prefs.edit().putInt(KEY_APPROVAL_MODE, mode).apply()
    }

    fun isUnrestricted(): Boolean = approvalMode() == MODE_ALLOW_ALL
    fun asksForEveryCall(): Boolean = approvalMode() == MODE_EVERY_CALL
    fun approvalModeIndex(): Int = approvalMode()
    fun approvalModeLabel(): String = when (approvalMode()) {
        MODE_EVERY_CALL -> "Ask every time"
        MODE_ALLOW_ALL -> "Unrestricted"
        else -> "Sensitive actions"
    }
    fun approvalModeDescription(): String = when (approvalMode()) {
        MODE_EVERY_CALL -> "Ask before every local, Device Use and connected MCP tool call."
        MODE_ALLOW_ALL -> "Skip prompts for explicitly enabled ordinary tools. Newly registered tools remain disabled until enabled; sensitive MCP actions, workspace code execution, file mutations and browser interactions still require confirmation."
        else -> "Ask for device interactions and connected remote actions. Enabled tools can read ordinary local data automatically, but shell commands, builds, file mutations and browser interactions require fresh confirmation."
    }

    companion object {
        const val MODE_SENSITIVE = 0
        const val MODE_EVERY_CALL = 1
        const val MODE_ALLOW_ALL = 2
        private const val KEY_REVOKED = "revoked_tool_ids"
        private const val KEY_ENABLED = "enabled_tool_ids"
        private const val KEY_ALLOWLIST_MIGRATED = "allowlist_migrated_v1"
        private const val KEY_APPROVAL_MODE = "approval_mode"
    }
}
