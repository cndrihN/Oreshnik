package com.cndrih.oreshnik.mcp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Local account metadata. Secrets remain in McpCredentialVault under account-scoped keys. */
class McpAccountStore(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_accounts_v1", Context.MODE_PRIVATE)

    @Synchronized fun list(connectorId: String? = null): List<McpAccount> = runCatching {
        val array = JSONArray(prefs.getString(KEY_ACCOUNTS, "[]"))
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            McpAccount(
                id = o.getString("id"), connectorId = o.getString("connectorId"),
                alias = o.getString("alias"), identity = o.optString("identity").takeIf { it.isNotBlank() },
                status = runCatching { McpAccount.Status.valueOf(o.optString("status", "DISCONNECTED")) }
                    .getOrDefault(McpAccount.Status.DISCONNECTED),
                grantedScopes = o.optJSONArray("scopes").toStringList(),
                accessTokenExpiresAtEpochMs = if (o.has("expiresAt") && !o.isNull("expiresAt")) o.optLong("expiresAt") else null,
                isDefault = o.optBoolean("isDefault", false),
                authMode = o.optString("authMode", "bearer"),
                headerName = o.optString("headerName").takeIf { it.isNotBlank() && it != "null" }
            )
        }.filter { connectorId == null || it.connectorId == connectorId }
    }.getOrDefault(emptyList())

    @Synchronized fun save(account: McpAccount) {
        require(account.alias.length <= 80) { "Account aliases must be 80 characters or fewer." }
        val existing = list().filterNot { it.id == account.id }
        require(existing.none {
            it.connectorId == account.connectorId && it.alias.equals(account.alias, ignoreCase = true)
        }) { "An account with this alias already exists for the connector." }
        val hasDefault = existing.any { it.connectorId == account.connectorId && it.isDefault }
        val makeDefault = account.isDefault || !hasDefault
        val all = existing.toMutableList()
        if (makeDefault) {
            for (i in all.indices) {
                if (all[i].connectorId == account.connectorId) all[i] = all[i].copy(isDefault = false)
            }
        }
        all += account.copy(isDefault = makeDefault)
        persist(all)
    }

    @Synchronized fun setDefault(accountId: String) {
        val selected = list().firstOrNull { it.id == accountId } ?: return
        persist(list().map { account ->
            if (account.connectorId == selected.connectorId) account.copy(isDefault = account.id == accountId)
            else account
        })
    }

    @Synchronized fun updateStatus(accountId: String, status: McpAccount.Status, identity: String? = null,
                                   scopes: List<String>? = null, expiresAtEpochMs: Long? = null) {
        val account = list().firstOrNull { it.id == accountId } ?: return
        save(account.copy(status = status, identity = identity ?: account.identity,
            grantedScopes = scopes ?: account.grantedScopes,
            accessTokenExpiresAtEpochMs = expiresAtEpochMs ?: account.accessTokenExpiresAtEpochMs))
    }

    @Synchronized fun remove(accountId: String) {
        val current = list()
        val removed = current.firstOrNull { it.id == accountId } ?: return
        val remaining = current.filterNot { it.id == accountId }.toMutableList()
        if (removed.isDefault) remaining.firstOrNull { it.connectorId == removed.connectorId }?.let { next ->
            val index = remaining.indexOfFirst { it.id == next.id }
            remaining[index] = next.copy(isDefault = true)
        }
        persist(remaining)
    }

    @Synchronized fun sessionId(accountId: String): String? = prefs.getString("session_" + accountId, null)

    @Synchronized fun saveSession(accountId: String, sessionId: String?) {
        val editor = prefs.edit()
        val key = "session_" + accountId
        if (sessionId.isNullOrBlank()) editor.remove(key) else editor.putString(key, sessionId)
        editor.apply()
    }

    @Synchronized fun clearSession(accountId: String) {
        prefs.edit().remove("session_" + accountId).apply()
    }

    @Synchronized fun defaultFor(connectorId: String): McpAccount? =
        list(connectorId).firstOrNull { it.isDefault } ?: list(connectorId).firstOrNull()

    @Synchronized fun migrateLegacyProfiles(profiles: List<McpServerProfile>) {
        val current = list().toMutableList()
        profiles.forEach { profile ->
            val legacyId = "legacy-" + profile.id
            if (current.none { it.id == legacyId }) current += McpAccount(
                id = legacyId, connectorId = profile.id, alias = profile.name,
                status = McpAccount.Status.DISCONNECTED,
                isDefault = current.none { it.connectorId == profile.id }
            )
        }
        persist(current)
    }

    private fun persist(accounts: List<McpAccount>) {
        val array = JSONArray()
        accounts.forEach { a -> array.put(JSONObject().put("id", a.id).put("connectorId", a.connectorId)
            .put("alias", a.alias).put("identity", a.identity ?: JSONObject.NULL)
            .put("status", a.status.name).put("scopes", JSONArray(a.grantedScopes))
            .put("expiresAt", a.accessTokenExpiresAtEpochMs ?: JSONObject.NULL).put("isDefault", a.isDefault)
            .put("authMode", a.authMode).put("headerName", a.headerName ?: JSONObject.NULL)) }
        prefs.edit().putString(KEY_ACCOUNTS, array.toString()).apply()
    }

    private fun JSONArray?.toStringList(): List<String> =
        this?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()

    companion object { private const val KEY_ACCOUNTS = "accounts_json" }
}
