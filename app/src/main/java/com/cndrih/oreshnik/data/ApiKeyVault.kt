package com.cndrih.oreshnik.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.cndrih.oreshnik.data.AndroidKeyStoreLock
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ApiKeyVault(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("credential_vault", Context.MODE_PRIVATE)
    private val alias = "ai_cn_provider_key"

    fun save(value: String, profileId: String = "default") {
        val primaryKey = storageKey(profileId)
        if (value.isBlank()) {
            prefs.edit().remove(primaryKey).apply()
            return
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val packed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            prefs.edit().putString(primaryKey, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
        } catch (error: Exception) {
            throw IllegalStateException("Unable to securely save the provider API key.", error)
        }
    }

    /**
     * A missing key is an empty string. A present but undecryptable key is an explicit error;
     * corruption or Keystore loss must not masquerade as an empty credential.
     */
    fun read(profileId: String = "default"): String {
        val stored = prefs.getString(storageKey(profileId), null)
            ?: prefs.getString(legacyStorageKey(profileId), null)
            ?: return ""
        try {
            val packed = Base64.decode(stored, Base64.NO_WRAP)
            require(packed.size > GCM_IV_BYTES) { "Encrypted provider key payload is incomplete" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, packed.copyOfRange(0, GCM_IV_BYTES)))
            return String(cipher.doFinal(packed.copyOfRange(GCM_IV_BYTES, packed.size)), Charsets.UTF_8)
        } catch (error: Exception) {
            throw IllegalStateException(
                "The saved API key for provider profile '" + profileId.take(48) +
                    "' cannot be decrypted. Re-enter the key; the stored value was not silently discarded.",
                error
            )
        }
    }

    private fun storageKey(profileId: String): String =
        if (profileId == "default") "ciphertext"
        else "ciphertext_" + sanitize(profileId) + "_" + digestId(profileId)

    /** Legacy slot for reading keys saved before profile IDs were collision-resistant. */
    private fun legacyStorageKey(profileId: String): String =
        if (profileId == "default") "ciphertext"
        else "ciphertext_" + sanitize(profileId)

    private fun sanitize(profileId: String): String =
        profileId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(64)

    private fun digestId(profileId: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(profileId.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }

    private fun key(): SecretKey = synchronized(AndroidKeyStoreLock.monitor) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return@synchronized it }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    companion object {
        private const val GCM_IV_BYTES = 12
    }
}
