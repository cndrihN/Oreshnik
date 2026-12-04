package com.cndrih.oreshnik.network

import android.content.Context
import java.security.MessageDigest

/**
 * Remembers model/capability pairs that a provider explicitly rejected with HTTP 404.
 * Transient failures and authentication errors are never cached. The short TTL lets provider
 * catalogues recover without repeatedly probing the same unavailable model on every attachment.
 */
internal class MediaCapabilityProbeCache(
    context: Context,
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "media_capability_probe_cache",
        Context.MODE_PRIVATE
    )

    fun isKnownUnsupported(providerId: String, endpoint: String, model: String, capability: String): Boolean {
        val key = key(providerId, endpoint, model, capability)
        val expiresAt = prefs.getLong(key, 0L)
        if (expiresAt <= nowMillis()) {
            if (expiresAt != 0L) prefs.edit().remove(key).apply()
            return false
        }
        return true
    }

    fun markUnsupported(providerId: String, endpoint: String, model: String, capability: String) {
        prefs.edit().putLong(
            key(providerId, endpoint, model, capability),
            nowMillis() + CACHE_TTL_MS
        ).apply()
    }

    private fun key(providerId: String, endpoint: String, model: String, capability: String): String {
        val source = listOf(providerId, endpoint.trim().trimEnd('/'), model, capability).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            digest.forEach { byte -> append("%02x".format(byte.toInt() and 0xff)) }
        }
        return "unsupported_$hex"
    }

    companion object {
        private const val CACHE_TTL_MS = 30L * 60L * 1000L
    }
}
