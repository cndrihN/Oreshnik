package com.cndrih.oreshnik.mcp

import java.io.IOException
import java.security.cert.CertificateException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpTlsCompatibilityTest {
    @Test
    fun detectsAndroidHostnameAwareTrustManagerFailureWhenNested() {
        val root = CertificateException(
            "Domain specific configurations require that hostname aware " +
                "checkServerTrusted(X509Certificate[], String, String) is used"
        )
        val wrapped = IOException("MCP connection failed", IOException("TLS handshake failed", root))

        assertTrue(isAndroidHostnameAwareTrustManagerFailure(wrapped))
    }

    @Test
    fun detectsHostnameAwareOverloadMessageWithoutExactAndroidPrefix() {
        val error = CertificateException(
            "checkServerTrusted(X509Certificate[], String, String) is required for this host"
        )

        assertTrue(isAndroidHostnameAwareTrustManagerFailure(error))
    }

    @Test
    fun doesNotMisclassifyOrdinaryCertificateFailures() {
        val error = IOException("SSL handshake failed", CertificateException("Trust anchor for certification path not found"))

        assertFalse(isAndroidHostnameAwareTrustManagerFailure(error))
    }

    @Test
    fun doesNotLoopOnCyclicCauseChains() {
        val error = IOException("wrapper")
        error.initCause(error)

        assertFalse(isAndroidHostnameAwareTrustManagerFailure(error))
    }
}
