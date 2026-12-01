package com.cndrih.oreshnik.mcp

import android.content.Context

/** Stores one optional connector-account override per conversation. */
class McpConversationAccountStore(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_conversation_accounts_v1", Context.MODE_PRIVATE)

    fun selected(sessionId: String?, connectorId: String): String? {
        if (sessionId.isNullOrBlank()) return null
        return prefs.getString(key(sessionId, connectorId), null)
    }

    fun select(sessionId: String?, connectorId: String, accountId: String?) {
        if (sessionId.isNullOrBlank()) return
        val editor = prefs.edit()
        val key = key(sessionId, connectorId)
        if (accountId.isNullOrBlank()) editor.remove(key) else editor.putString(key, accountId)
        editor.apply()
    }

    fun removeAccount(accountId: String) {
        prefs.all.forEach { (key, value) ->
            if (value == accountId) prefs.edit().remove(key).apply()
        }
    }

    private fun key(sessionId: String, connectorId: String): String =
        "binding_" + token(sessionId) + "_" + token(connectorId)

    private fun token(value: String): String = android.util.Base64.encodeToString(
        value.toByteArray(Charsets.UTF_8),
        android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
    )
}
