package com.cndrih.oreshnik.tools

import android.content.Context

/**
 * Tools are available by default; the user can switch individual tools off. Sensitive actions (root commands,
 * Device Use, remote MCP calls) still ask for approval every time they run.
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

    companion object { private const val KEY_REVOKED = "revoked_tool_ids" }
}
