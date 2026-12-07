package com.cndrih.oreshnik.tools

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WebSearchNetworkPolicyTest {
    @Test
    fun rejectsPrivateAndReservedIpLiteralDestinationsBeforeConnection() {
        listOf(
            "http://127.0.0.1/",
            "http://10.0.0.8/",
            "http://192.168.1.1/",
            "http://169.254.169.254/",
            "http://100.64.0.1/",
            "https://[::1]/",
            "https://[fc00::1]/",
            "https://[fe80::1]/"
        ).forEach { value ->
            try {
                WebSearch.validatePublicWebTarget(value.toHttpUrl())
                throw AssertionError("Expected private destination to be blocked: $value")
            } catch (expected: IOException) {
                assertTrue(expected.message.orEmpty().startsWith("Blocked"))
            }
        }
    }

    @Test
    fun acceptsPublicHostnamesForSubsequentDnsAndSocketValidation() {
        WebSearch.validatePublicWebTarget("https://example.com/article".toHttpUrl())
        WebSearch.validatePublicWebTarget("http://www.example.org/".toHttpUrl())
    }

    @Test
    fun rejectsUrlsContainingEmbeddedCredentials() {
        try {
            WebSearch.validatePublicWebTarget("https://user:secret@example.com/".toHttpUrl())
            throw AssertionError("Expected credential-bearing URL to be blocked")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("user-info"))
        }
    }
}
