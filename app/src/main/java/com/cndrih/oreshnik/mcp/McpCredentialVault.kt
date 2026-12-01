package com.cndrih.oreshnik.mcp

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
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

    fun read(serverId: String): String = runCatching {
        val packed = Base64.decode(prefs.getString(serverId, null) ?: return "", Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
        String(cipher.doFinal(packed.copyOfRange(12, packed.size)), Charsets.UTF_8)
    }.getOrDefault("")

    /** Store OAuth access/refresh tokens as one authenticated encrypted payload per account. */
    fun saveTokenSet(accountId: String, tokens: McpOAuthTokenSet) {
        val payload = JSONObject()
            .put("accessToken", tokens.accessToken)
            .put("refreshToken", tokens.refreshToken ?: JSONObject.NULL)
            .put("expiresAt", tokens.expiresAtEpochMs ?: JSONObject.NULL)
            .put("scopes", JSONArray(tokens.scopes))
        save("account:$accountId", payload.toString())
    }

    fun readTokenSet(accountId: String): McpOAuthTokenSet? = runCatching {
        val payload = JSONObject(read("account:$accountId").takeIf { it.isNotBlank() } ?: return null)
        val scopes = payload.optJSONArray("scopes") ?: JSONArray()
        McpOAuthTokenSet(
            accessToken = payload.getString("accessToken"),
            refreshToken = payload.optString("refreshToken").takeIf { it.isNotBlank() && it != "null" },
            expiresAtEpochMs = if (payload.has("expiresAt") && !payload.isNull("expiresAt")) payload.optLong("expiresAt") else null,
            scopes = (0 until scopes.length()).map { scopes.optString(it) }
        )
    }.getOrNull()

    fun deleteAccount(accountId: String) { delete("account:$accountId") }

    fun delete(serverId: String) { prefs.edit().remove(serverId).apply() }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
}
