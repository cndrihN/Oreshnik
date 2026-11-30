package com.cndrih.oreshnik.skills

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * User-managed, per-agent persistent notes encrypted with an Android Keystore AES-GCM key.
 * Memory is bounded and injected as context, never as a system-level instruction.
 */
class AgentMemoryStore(context: Context) {
    private val prefs = context.getSharedPreferences("agent_memory_v1", Context.MODE_PRIVATE)

    fun read(agentId: String): String {
        require(agentId.isNotBlank()) { "Agent ID is required." }
        val stored = prefs.getString(key(agentId), null) ?: return ""
        return runCatching { decrypt(stored) }
            .getOrElse { throw IllegalStateException("Unable to decrypt this agent's saved memory. It has not been overwritten.", it) }
    }

    fun save(agentId: String, content: String) {
        require(agentId.isNotBlank()) { "Agent ID is required." }
        require(content.length <= MAX_CHARS) { "Agent memory cannot exceed $MAX_CHARS characters." }
        val encrypted = encrypt(content.trim())
        check(prefs.edit().putString(key(agentId), encrypted).commit()) { "Unable to persist encrypted agent memory." }
    }

    fun clear(agentId: String) {
        require(agentId.isNotBlank()) { "Agent ID is required." }
        check(prefs.edit().remove(key(agentId)).commit()) { "Unable to clear agent memory." }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + encrypted
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val combined = Base64.decode(value, Base64.NO_WRAP)
        require(combined.size > GCM_IV_BYTES) { "Encrypted memory payload is incomplete." }
        val iv = combined.copyOfRange(0, GCM_IV_BYTES)
        val encrypted = combined.copyOfRange(GCM_IV_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private fun key(agentId: String) = "memory_$agentId"

    companion object {
        const val MAX_CHARS = 12_000
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "ai_cn_agent_memory_aes_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}
