package com.cndrih.oreshnik.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpOAuthIdentityTest {
    @Test
    fun prefersProviderDisplayNameOverEmail() {
        val identity = mcpOAuthIdentityLabel(
            JSONObject()
                .put("name", "  Casper   Ndrih ")
                .put("preferred_username", "casper")
                .put("email", "casper@example.test")
                .put("email_verified", true)
        )

        assertEquals("Casper Ndrih", identity)
    }

    @Test
    fun doesNotExposeAnUnverifiedEmailAsTheAccountIdentity() {
        val identity = mcpOAuthIdentityLabel(
            JSONObject()
                .put("email", "someone@example.test")
                .put("email_verified", false)
        )

        assertNull(identity)
    }

    @Test
    fun usesProviderLoginWhenNameIsNotPublished() {
        val identity = mcpOAuthIdentityLabel(
            JSONObject().put("login", "casper-ndrih")
        )

        assertEquals("casper-ndrih", identity)
    }
}
