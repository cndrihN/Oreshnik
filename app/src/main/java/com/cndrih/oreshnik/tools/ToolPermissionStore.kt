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
        MODE_EVERY_CALL -> "Ask before every enabled local, Workspace, browser, Device Use and connected MCP tool call."
        MODE_ALLOW_ALL -> "No Oreshnik in-app confirmation dialogs for enabled local or connected MCP tools, including Workspace commands, builds, file changes, browser actions and sensitive connector calls. Explicit tool blocks and Android OS permissions remain enforced."
        else -> "Confirm sensitive Workspace commands, builds, file changes, browser actions, Device Use actions and connected remote operations. Read-only enabled tools can run automatically."
    }

    /**
     * When a user had every previously registered tool enabled (for example, using Turn all
     * tools on), migrate the new read-only/delegation-only swarm tool into that same allow-list.
     * Users with a partial allow-list keep their existing choices and must enable the new tool
     * explicitly in Settings > Tool permissions.
     */
    fun migrateNewSafeTool(toolId: String, registeredIds: Collection<String>) = synchronized(lock) {
        val marker = KEY_SAFE_TOOL_MIGRATION_PREFIX + toolId
        if (prefs.getBoolean(marker, false)) return@synchronized
        val previousIds = registeredIds.filter { it != toolId && it.isNotBlank() }.toSet()
        val enabled = enabledToolIds()
        val hadAllPreviousToolsEnabled = previousIds.isNotEmpty() && previousIds.all { it in enabled }
        val next = if (hadAllPreviousToolsEnabled) enabled + toolId else enabled
        check(prefs.edit()
            .putStringSet(KEY_ENABLED, next)
            .putBoolean(marker, true)
            .commit()) { "Unable to migrate safe tool permission: $toolId" }
    }

    companion object {
        const val MODE_SENSITIVE = 0
        const val MODE_EVERY_CALL = 1
        const val MODE_ALLOW_ALL = 2
        private const val KEY_REVOKED = "revoked_tool_ids"
        private const val KEY_ENABLED = "enabled_tool_ids"
        private const val KEY_ALLOWLIST_MIGRATED = "allowlist_migrated_v1"
        private const val KEY_APPROVAL_MODE = "approval_mode"
        private const val KEY_SAFE_TOOL_MIGRATION_PREFIX = "safe_tool_migrated_"
    }
}
