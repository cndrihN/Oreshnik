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
                isDefault = o.optBoolean("isDefault", false)
            )
        }.filter { connectorId == null || it.connectorId == connectorId }
    }.getOrDefault(emptyList())

    @Synchronized fun save(account: McpAccount) {
        val all = list().filterNot { it.id == account.id }.toMutableList()
        if (account.isDefault) for (i in all.indices) {
            if (all[i].connectorId == account.connectorId && all[i].isDefault) all[i] = all[i].copy(isDefault = false)
        }
        all += account
        persist(all)
    }

    @Synchronized fun remove(accountId: String) = persist(list().filterNot { it.id == accountId })

    @Synchronized fun defaultFor(connectorId: String): McpAccount? =
        list(connectorId).firstOrNull { it.isDefault } ?: list(connectorId).firstOrNull()

    @Synchronized fun migrateLegacyProfiles(profiles: List<McpServerProfile>) {
        val current = list().toMutableList()
        profiles.forEach { profile ->
            val legacyId = "legacy-" + profile.id
            if (current.none { it.id == legacyId }) current += McpAccount(
                id = legacyId, connectorId = profile.id, alias = profile.name,
                status = if (profile.enabled) McpAccount.Status.CONNECTED else McpAccount.Status.DISCONNECTED,
                isDefault = true
            )
        }
        persist(current)
    }

    private fun persist(accounts: List<McpAccount>) {
        val array = JSONArray()
        accounts.forEach { a -> array.put(JSONObject().put("id", a.id).put("connectorId", a.connectorId)
            .put("alias", a.alias).put("identity", a.identity ?: JSONObject.NULL)
            .put("status", a.status.name).put("scopes", JSONArray(a.grantedScopes))
            .put("expiresAt", a.accessTokenExpiresAtEpochMs ?: JSONObject.NULL).put("isDefault", a.isDefault)) }
        prefs.edit().putString(KEY_ACCOUNTS, array.toString()).apply()
    }

    private fun JSONArray?.toStringList(): List<String> =
        this?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()

    companion object { private const val KEY_ACCOUNTS = "accounts_json" }
}
