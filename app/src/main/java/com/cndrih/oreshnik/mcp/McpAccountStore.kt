package com.cndrih.oreshnik.mcp

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure migration policy so account migration can be regression-tested without Android storage.
 * A legacy row is retained/created only when the caller confirms that real credentials exist.
 */
internal fun migrateLegacyMcpAccountList(
    existingAccounts: List<McpAccount>,
    profiles: List<McpServerProfile>,
    hasLegacyCredentials: (connectorId: String) -> Boolean
): List<McpAccount> {
    val migrated = existingAccounts.filterNot { account ->
        account.id == "legacy-${account.connectorId}" && !hasLegacyCredentials(account.connectorId)
    }.toMutableList()

    profiles.forEach { profile ->
        val legacyId = "legacy-${profile.id}"
        if (hasLegacyCredentials(profile.id) && migrated.none { it.id == legacyId }) {
            val alreadyHasDefault = migrated.any {
                it.connectorId == profile.id && it.isDefault
            }
            migrated += McpAccount(
                id = legacyId,
                connectorId = profile.id,
                alias = profile.name,
                status = McpAccount.Status.DISCONNECTED,
                isDefault = !alreadyHasDefault
            )
        }
    }
    return migrated
}

/**
 * Remove orphaned failed-authentication rows left by previous builds. Keep accounts that
 * still have credentials/pending OAuth, and keep intentionally unauthenticated accounts.
 */
internal fun pruneFailedMcpAccountList(
    existingAccounts: List<McpAccount>,
    hasAccountCredentials: (account: McpAccount) -> Boolean
): List<McpAccount> = existingAccounts.filterNot { account ->
    account.status == McpAccount.Status.ERROR &&
        account.authMode != "none" &&
        !hasAccountCredentials(account)
}

/** Local account metadata. Secrets remain in McpCredentialVault under account-scoped keys. */
class McpAccountStore(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_accounts_v1", Context.MODE_PRIVATE)
    @Volatile private var unreadableRowsDetected = false

    fun hasUnreadableData(): Boolean = unreadableRowsDetected

    @Synchronized fun list(connectorId: String? = null): List<McpAccount> {
        val raw = prefs.getString(KEY_ACCOUNTS, "[]") ?: "[]"
        val array = try { JSONArray(raw) } catch (error: Exception) {
            unreadableRowsDetected = true
            preserveUnreadablePayload(raw, "Saved MCP account list is unreadable (" + error.javaClass.simpleName + "); refusing to overwrite it.")
            return emptyList()
        }
        val accounts = ArrayList<McpAccount>(array.length())
        var skipped = 0
        for (i in 0 until array.length()) {
            val account = runCatching { parseAccount(array.getJSONObject(i)) }.getOrNull()
            if (account == null) skipped++ else accounts += account
        }
        if (skipped > 0) {
            unreadableRowsDetected = true
            preserveUnreadablePayload(raw, "Skipped " + skipped + " unreadable MCP account row(s); refusing to overwrite the original list.")
        }
        return accounts.filter { connectorId == null || it.connectorId == connectorId }
    }

    private fun parseAccount(o: JSONObject): McpAccount = McpAccount(
        id = o.getString("id"), connectorId = o.getString("connectorId"),
        alias = o.getString("alias").trim(), identity = o.optString("identity")
            .takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) },
        status = runCatching { McpAccount.Status.valueOf(o.optString("status", "DISCONNECTED")) }
            .getOrDefault(McpAccount.Status.DISCONNECTED),
        grantedScopes = o.optJSONArray("scopes").toStringList(),
        accessTokenExpiresAtEpochMs = if (o.has("expiresAt") && !o.isNull("expiresAt")) o.optLong("expiresAt") else null,
        isDefault = o.optBoolean("isDefault", false),
        authMode = o.optString("authMode", "bearer"),
        headerName = o.optString("headerName").takeIf { it.isNotBlank() && it != "null" },
        authUsername = o.optString("authUsername").takeIf { it.isNotBlank() && it != "null" }
    )

    private fun preserveUnreadablePayload(raw: String, reason: String) {
        if (!prefs.contains(KEY_UNREADABLE_BACKUP)) {
            prefs.edit().putString(KEY_UNREADABLE_BACKUP, raw).commit()
        }
        AppFileLogger.warn("McpAccounts", reason)
    }
    /**
     * Returns a display alias that is unique within this connector. Existing account labels are retained;
     * a repeated preferred label receives a stable numeric suffix rather than blocking OAuth sign-in.
     */
    @Synchronized fun uniqueAlias(connectorId: String, preferred: String): String {
        val base = preferred.trim().ifBlank { "Account" }.take(80)
        val used = list(connectorId).map { it.alias.trim().lowercase() }.toSet()
        if (base.lowercase() !in used) return base
        var suffix = 2
        while (true) {
            val tail = " ($suffix)"
            val candidate = base.take((80 - tail.length).coerceAtLeast(1)) + tail
            if (candidate.lowercase() !in used) return candidate
            suffix++
        }
    }

    @Synchronized fun save(account: McpAccount) {
        val alias = account.alias.trim()
        require(alias.isNotBlank()) { "Account name is required." }
        require(alias.length <= 80) { "Account aliases must be 80 characters or fewer." }
        val current = list().firstOrNull { it.id == account.id }
        val existing = list().filterNot { it.id == account.id }
        val aliasChanged = current == null || current.connectorId != account.connectorId ||
            !current.alias.equals(alias, ignoreCase = true)
        // Old releases could already have duplicate labels. Permit status/token updates to an unchanged
        // saved account; enforce uniqueness for new accounts and actual alias changes.
        if (aliasChanged) {
            require(existing.none {
                it.connectorId == account.connectorId && it.alias.equals(alias, ignoreCase = true)
            }) { "An account with this alias already exists for the connector." }
        }
        val hasDefault = existing.any { it.connectorId == account.connectorId && it.isDefault }
        val makeDefault = account.isDefault || !hasDefault
        val all = existing.toMutableList()
        if (makeDefault) {
            for (i in all.indices) {
                if (all[i].connectorId == account.connectorId) all[i] = all[i].copy(isDefault = false)
            }
        }
        val identity = account.identity?.trim()?.takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) }
        all += account.copy(alias = alias, identity = identity, isDefault = makeDefault)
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

    @Synchronized fun defaultFor(connectorId: String): McpAccount? =
        list(connectorId).firstOrNull { it.isDefault } ?: list(connectorId).firstOrNull()

    /**
     * Migrate only accounts that have credentials from the pre-account connector store.
     * Earlier builds created an empty "legacy-<connector>" row for every profile; those
     * placeholders are removed instead of being presented as real saved accounts.
     */
    @Synchronized fun migrateLegacyProfiles(
        profiles: List<McpServerProfile>,
        hasLegacyCredentials: (connectorId: String) -> Boolean
    ) {
        val existing = list()
        if (unreadableRowsDetected) {
            AppFileLogger.warn("McpAccounts", "Skipped migration because saved MCP accounts contain unreadable rows.")
            return
        }
        persist(migrateLegacyMcpAccountList(existing, profiles, hasLegacyCredentials))
    }

    @Synchronized fun pruneFailedAccounts(hasAccountCredentials: (McpAccount) -> Boolean) {
        val existing = list()
        if (unreadableRowsDetected) {
            AppFileLogger.warn("McpAccounts", "Skipped pruning because saved MCP accounts contain unreadable rows.")
            return
        }
        persist(pruneFailedMcpAccountList(existing, hasAccountCredentials))
    }

    private fun persist(accounts: List<McpAccount>) {
        check(!unreadableRowsDetected) {
            "Saved MCP account data contains unreadable rows. The original account list was backed up and will not be overwritten."
        }
        val array = JSONArray()
        accounts.forEach { a -> array.put(JSONObject().put("id", a.id).put("connectorId", a.connectorId)
            .put("alias", a.alias).put("identity", a.identity ?: JSONObject.NULL)
            .put("status", a.status.name).put("scopes", JSONArray(a.grantedScopes))
            .put("expiresAt", a.accessTokenExpiresAtEpochMs ?: JSONObject.NULL).put("isDefault", a.isDefault)
            .put("authMode", a.authMode).put("headerName", a.headerName ?: JSONObject.NULL)
            .put("authUsername", a.authUsername ?: JSONObject.NULL)) }
        prefs.edit().putString(KEY_ACCOUNTS, array.toString()).apply()
    }

    private fun JSONArray?.toStringList(): List<String> =
        this?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()

    companion object {
        private const val KEY_ACCOUNTS = "accounts_json"
        private const val KEY_UNREADABLE_BACKUP = "accounts_json_unreadable_backup"
    }
}
