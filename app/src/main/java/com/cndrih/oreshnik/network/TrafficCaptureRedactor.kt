package com.cndrih.oreshnik.network

/**
 * Redacts common authentication material before packet-derived text can reach an AI model.
 * Traffic payloads are untrusted data; this is defense in depth, not a guarantee that arbitrary
 * application-specific secrets in plaintext bodies can all be recognized.
 */
internal object TrafficCaptureRedactor {
    fun redact(raw: String, maxChars: Int = 28_000): String {
        require(maxChars > 0) { "maxChars must be positive" }
        var safe = raw
            .replace(
                Regex("""(?im)^\s*(Authorization|Proxy-Authorization|Cookie|Set-Cookie|Api-Key|X-Api-Key|X-Goog-Api-Key|X-Auth-Token|X-Access-Token|X-Session-Token|X-Amz-Security-Token|X-Csrf-Token)\s*:\s*[^\r\n]*"""),
                "$1: [REDACTED]"
            )
            .replace(
                Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*"""),
                "$1[REDACTED]"
            )
            .replace(
                Regex("""(?i)([?&](?:access_token|refresh_token|id_token|token|api[_-]?key|x-goog-api-key|key|client[_-]?secret|password|passwd|secret|session|session_token)=)[^&\s]+"""),
                "$1[REDACTED]"
            )
            .replace(
                Regex("""(?i)(["']?(?:password|passwd|passcode|pin|otp|token|access_token|refresh_token|id_token|api[_-]?key|x-goog-api-key|key|client[_-]?secret|secret|session|session_token)["']?\s*[:=]\s*["']?)[^"'&,}\s]+"""),
                "$1[REDACTED]"
            )
        safe = safe.replace(
            Regex("""(?i)(https?://)[^/@:\s]+:[^/@\s]+@"""),
            "$1[REDACTED]@"
        )
        if (safe.length > maxChars) {
            safe = safe.take(maxChars) + "\n[Capture output truncated at the safe model-context limit.]"
        }
        return safe
    }
}
