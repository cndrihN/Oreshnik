package com.cndrih.oreshnik.mcp

import java.util.Collections
import java.util.IdentityHashMap

/**
 * Identifies Android's exact failure when a TLS client calls the hostname-unaware
 * X509TrustManager overload while the app has per-domain network-security config.
 *
 * This is an app HTTP-engine compatibility problem, not evidence that a remote
 * certificate is invalid or that the user supplied a bad connector credential.
 */
internal fun isAndroidHostnameAwareTrustManagerFailure(error: Throwable): Boolean {
    var current: Throwable? = error
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    repeat(12) {
        val cause = current ?: return false
        if (!visited.add(cause)) return false
        val message = cause.message.orEmpty()
        if (
            message.contains(
                "Domain specific configurations require that hostname aware",
                ignoreCase = true
            ) ||
            message.contains(
                "checkServerTrusted(X509Certificate[], String, String)",
                ignoreCase = true
            )
        ) {
            return true
        }
        current = cause.cause
    }
    return false
}
