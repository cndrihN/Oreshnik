package com.cndrih.oreshnik.tools

import android.content.Context

/**
 * Per-tool enable/disable state plus a global in-app confirmation policy.
 * ALLOW_ALL skips Oreshnik dialogs only; it never grants Android permissions, VPN consent,
 * Accessibility or the Android superuser manager's authorization.
 */
class ToolPermissionStore(context: Context) {
    private val prefs = context.getSharedPreferences("tool_permissions", Context.MODE_PRIVATE)

    fun isGranted(toolId: String): Boolean = toolId !in revokedToolIds()

    fun grant(toolId: String) {
        prefs.edit().putStringSet(KEY_REVOKED, revokedToolIds().toMutableSet().apply { remove(toolId) }).apply()
    }

    fun revoke(toolId: String) {
        prefs.edit().putStringSet(KEY_REVOKED, revokedToolIds().toMutableSet().apply { add(toolId) }).apply()
    }

    fun revokedToolIds(): Set<String> = prefs.getStringSet(KEY_REVOKED, emptySet()).orEmpty().toSet()
    fun grantAll() { prefs.edit().remove(KEY_REVOKED).apply() }

    fun approvalMode(): Int = prefs.getInt(KEY_APPROVAL_MODE, MODE_SENSITIVE).coerceIn(MODE_SENSITIVE, MODE_ALLOW_ALL)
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
        MODE_ALLOW_ALL -> "Skip prompts for enabled tools except sensitive MCP actions, which always require confirmation. Android-level approvals still apply."
        else -> "Ask for device interactions and connected remote actions; ordinary enabled local tools run automatically."
    }

    companion object {
        const val MODE_SENSITIVE = 0
        const val MODE_EVERY_CALL = 1
        const val MODE_ALLOW_ALL = 2
        private const val KEY_REVOKED = "revoked_tool_ids"
        private const val KEY_APPROVAL_MODE = "approval_mode"
    }
}
