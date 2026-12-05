package com.cndrih.oreshnik.mcp

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.cndrih.oreshnik.AppFileLogger
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores per-server bearer tokens encrypted with an Android Keystore AES-GCM key. */
class McpCredentialVault(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_credentials", Context.MODE_PRIVATE)
    private val alias = "ai_cn_mcp_credentials"

    fun save(serverId: String, value: String) {
        if (value.isBlank()) {
            prefs.edit().remove(serverId).apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val packed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(serverId, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    fun read(serverId: String): String {
        if (!prefs.contains(serverId)) return ""
        return try {
            decrypt(serverId)
        } catch (error: Exception) {
            AppFileLogger.warn("McpVault", "Stored credential '" + serverId.substringBefore(':') +
                "' could not be decrypted (" + error.javaClass.simpleName + "); reconnect is required.")
            ""
        }
    }

    fun isUnreadable(serverId: String): Boolean =
        prefs.contains(serverId) && runCatching { decrypt(serverId) }.isFailure

    fun isTokenSetUnreadable(accountId: String): Boolean {
        val key = "oauth_account:$accountId"
        if (!prefs.contains(key)) return false
        val payload = read(key)
        if (payload.isBlank()) return true
        return runCatching { JSONObject(payload).getString("accessToken").isNotBlank() }
            .getOrDefault(false).not()
    }

    private fun decrypt(serverId: String): String {
        val packed = Base64.decode(prefs.getString(serverId, null) ?: return "", Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
        return String(cipher.doFinal(packed.copyOfRange(12, packed.size)), Charsets.UTF_8)
    }

    // Commit token rotations before returning: providers may invalidate the previous refresh token immediately.
    private fun saveDurable(serverId: String, value: String) {
        val editor = prefs.edit()
        if (value.isBlank()) {
            editor.remove(serverId)
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val packed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            editor.putString(serverId, Base64.encodeToString(packed, Base64.NO_WRAP))
        }
        check(editor.commit()) { "Could not durably persist the MCP credential." }
    }

    /** Store OAuth access/refresh tokens as one authenticated encrypted payload per account. */
    fun saveTokenSet(accountId: String, tokens: McpOAuthTokenSet) {
        val payload = JSONObject()
            .put("accessToken", tokens.accessToken)
            .put("refreshToken", tokens.refreshToken ?: JSONObject.NULL)
            .put("expiresAt", tokens.expiresAtEpochMs ?: JSONObject.NULL)
            .put("scopes", JSONArray(tokens.scopes))
            .put("clientId", tokens.clientId ?: JSONObject.NULL)
            .put("clientSecret", tokens.clientSecret ?: JSONObject.NULL)
            .put("tokenEndpoint", tokens.tokenEndpoint ?: JSONObject.NULL)
            .put("authorizationServer", tokens.authorizationServer ?: JSONObject.NULL)
            .put("resource", tokens.resource ?: JSONObject.NULL)
        saveDurable("oauth_account:$accountId", payload.toString())
    }

    fun readTokenSet(accountId: String): McpOAuthTokenSet? = runCatching {
        val payload = JSONObject(read("oauth_account:$accountId").takeIf { it.isNotBlank() } ?: return null)
        val scopes = payload.optJSONArray("scopes") ?: JSONArray()
        McpOAuthTokenSet(
            accessToken = payload.getString("accessToken"),
            refreshToken = payload.optString("refreshToken").takeIf { it.isNotBlank() && it != "null" },
            expiresAtEpochMs = if (payload.has("expiresAt") && !payload.isNull("expiresAt")) payload.optLong("expiresAt") else null,
            scopes = (0 until scopes.length()).map { scopes.optString(it) },
            clientId = payload.optString("clientId").takeIf { it.isNotBlank() && it != "null" },
            clientSecret = payload.optString("clientSecret").takeIf { it.isNotBlank() && it != "null" },
            tokenEndpoint = payload.optString("tokenEndpoint").takeIf { it.isNotBlank() && it != "null" },
            authorizationServer = payload.optString("authorizationServer").takeIf { it.isNotBlank() && it != "null" },
            resource = payload.optString("resource").takeIf { it.isNotBlank() && it != "null" }
        )
    }.getOrNull()

    fun saveAccountBearer(accountId: String, value: String) = save("account_bearer:$accountId", value)

    fun saveAccountSession(accountId: String, value: String?) {
        if (value.isNullOrBlank()) delete("account_session:$accountId")
        else save("account_session:$accountId", value)
    }

    fun readAccountSession(accountId: String): String? =
        read("account_session:$accountId").takeIf { it.isNotBlank() }

    fun readAccountBearer(accountId: String): String = read("account_bearer:$accountId")

    fun saveAccountHeaderValue(accountId: String, value: String) = save("account_header:$accountId", value)

    fun readAccountHeaderValue(accountId: String): String = read("account_header:$accountId")

    /** WordPress Application Passwords and other HTTP Basic secrets remain Keystore-encrypted. */
    fun saveAccountBasicPassword(accountId: String, value: String) = save("account_basic_password:$accountId", value)

    fun readAccountBasicPassword(accountId: String): String = read("account_basic_password:$accountId")

    fun deleteAccountBasicPassword(accountId: String) = delete("account_basic_password:$accountId")

    fun savePendingOAuth(accountId: String, value: String) = saveDurable("oauth_pending:$accountId", value)

    fun readPendingOAuth(accountId: String): String = read("oauth_pending:$accountId")

    fun clearPendingOAuth(accountId: String) = delete("oauth_pending:$accountId")

    fun deleteAccount(accountId: String) {
        delete("account:$accountId")
        delete("account_bearer:$accountId")
        delete("account_header:$accountId")
        delete("account_basic_password:$accountId")
        delete("account_session:$accountId")
        delete("oauth_account:$accountId")
        delete("oauth_pending:$accountId")
    }

    fun delete(serverId: String) { prefs.edit().remove(serverId).apply() }

    private fun key(): SecretKey = synchronized(KEY_LOCK) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return@synchronized it }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private companion object {
        private val KEY_LOCK = Any()
    }
}
