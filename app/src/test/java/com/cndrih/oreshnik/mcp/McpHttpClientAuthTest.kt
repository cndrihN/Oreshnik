package com.cndrih.oreshnik.mcp

import okhttp3.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class McpHttpClientAuthTest {
    @Test
    fun createsStandardHttpBasicAuthorizationHeader() {
        val header = mcpAuthorizationHeader(
            bearerToken = "",
            basicUsername = "wp_operator",
            basicPassword = "xxxx xxxx xxxx xxxx"
        )

        assertEquals(Credentials.basic("wp_operator", "xxxx xxxx xxxx xxxx"), header)
        assertTrue(header!!.startsWith("Basic "))
    }

    @Test
    fun preservesBearerAuthenticationForExistingMcpProviders() {
        assertEquals(
            "Bearer provider-issued-token",
            mcpAuthorizationHeader("provider-issued-token", null, "")
        )
    }

    @Test
    fun allowsExplicitUnauthenticatedProvider() {
        assertNull(mcpAuthorizationHeader("", null, ""))
    }

    @Test
    fun rejectsIncompleteBasicCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            mcpAuthorizationHeader("", "wp_operator", "")
        }
        assertThrows(IllegalArgumentException::class.java) {
            mcpAuthorizationHeader("", null, "password-without-username")
        }
    }

    @Test
    fun rejectsAmbiguousMixedBearerAndBasicCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            mcpAuthorizationHeader("bearer-token", "wp_operator", "application-password")
        }
    }
}
