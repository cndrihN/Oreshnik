package com.cndrih.oreshnik.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrafficCaptureRedactorTest {
    @Test
    fun redactsAuthenticationHeadersAndBearerTokens() {
        val safe = TrafficCaptureRedactor.redact(
            "Authorization: Bearer secret-token\nCookie: session=private-cookie\nX-Api-Key: private-key"
        )

        assertFalse(safe.contains("secret-token"))
        assertFalse(safe.contains("private-cookie"))
        assertFalse(safe.contains("private-key"))
        assertTrue(safe.contains("Authorization: [REDACTED]"))
        assertTrue(safe.contains("Cookie: [REDACTED]"))
    }

    @Test
    fun redactsJsonFieldsAndUrlCredentials() {
        val safe = TrafficCaptureRedactor.redact(
            """{"password":"p@ss","refresh_token":"refresh-value"} https://example.test/?api_key=key-value"""
        )

        assertFalse(safe.contains("p@ss"))
        assertFalse(safe.contains("refresh-value"))
        assertFalse(safe.contains("key-value"))
        assertTrue(safe.contains("[REDACTED]"))
    }

    @Test
    fun redactsGoogleApiKeyHeaderGenericKeyQueryAndUrlUserInfo() {
        val safe = TrafficCaptureRedactor.redact(
            "X-Goog-Api-Key: header-secret\\nhttps://user:pass@example.test/path?key=query-secret"
        )
        assertFalse(safe.contains("header-secret"))
        assertFalse(safe.contains("query-secret"))
        assertFalse(safe.contains("user:pass"))
        assertTrue(safe.contains("[REDACTED]"))
    }

    @Test
    fun retainsUsefulNetworkMetadataAndAppliesOutputLimit() {
        val safe = TrafficCaptureRedactor.redact(
            "TCP 192.0.2.10:51822 -> 198.51.100.20:443 SNI=example.test",
            maxChars = 30
        )

        assertTrue(safe.startsWith("TCP 192.0.2.10:51822"))
        assertTrue(safe.contains("[Capture output truncated"))
    }
}
