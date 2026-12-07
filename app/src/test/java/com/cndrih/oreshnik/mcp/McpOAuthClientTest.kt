package com.cndrih.oreshnik.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class McpOAuthClientTest {
    private val metadata = McpOAuthMetadata(
        resourceMetadataUrl = "https://mcp.example.test/.well-known/oauth-protected-resource",
        authorizationServer = "https://auth.example.test",
        authorizationEndpoint = "https://auth.example.test/authorize",
        tokenEndpoint = "https://auth.example.test/token",
        registrationEndpoint = null,
        scopesSupported = listOf("read"),
        codeChallengeMethods = listOf("S256")
    )

    private val pending = McpOAuthAuthorization(
        authorizationUrl = "https://auth.example.test/authorize?client_id=client",
        state = "expected-state",
        verifier = "pkce-verifier",
        redirectUri = "com.cndrih.oreshnik://oauth/callback",
        metadata = metadata,
        clientId = "client-id",
        clientSecret = null,
        resource = "https://mcp.example.test/mcp",
        scopes = listOf("read")
    )

    @Test
    fun automaticRegistrationPrefersCimdWhenTheProviderAdvertisesIt() {
        val metadata = this.metadata.copy(
            registrationEndpoint = "https://auth.example.test/register",
            clientIdMetadataDocumentSupported = true
        )
        assertEquals(
            McpConnectorManifest.Registration.CIMD,
            selectAutomaticMcpOAuthRegistration(metadata)
        )
        assertEquals(
            "https://cndrihn.github.io/Oreshnik/oauth-client-metadata.json",
            ORESHNIK_OAUTH_CLIENT_ID_METADATA_URL
        )
    }

    @Test
    fun automaticRegistrationFallsBackToDynamicRegistrationWhenCimdIsNotSupported() {
        val metadata = this.metadata.copy(
            registrationEndpoint = "https://auth.example.test/register",
            clientIdMetadataDocumentSupported = false
        )
        assertEquals(
            McpConnectorManifest.Registration.DYNAMIC,
            selectAutomaticMcpOAuthRegistration(metadata)
        )
    }

    @Test
    fun automaticRegistrationDoesNotAssumeUnadvertisedRegistrationSupport() {
        val metadata = this.metadata.copy(
            registrationEndpoint = null,
            clientIdMetadataDocumentSupported = false
        )
        assertEquals(
            McpConnectorManifest.Registration.PRE_REGISTERED,
            selectAutomaticMcpOAuthRegistration(metadata)
        )
    }

    @Test
    fun defaultScopesUseChallengeRequirementsNotAdvertisedCatalog() {
        val serverMetadata = metadata.copy(
            scopesSupported = listOf("resource.read", "resource.write"),
            requiredScopes = listOf("resource.read")
        )
        assertEquals(
            listOf("resource.read"),
            selectMcpOAuthScopes(emptyList(), serverMetadata)
        )
        assertEquals(
            listOf("resource.read", "resource.write"),
            selectMcpOAuthScopes(
                emptyList(),
                serverMetadata.copy(requiredScopes = listOf("resource.read", "resource.write"))
            )
        )
        assertEquals(
            listOf("custom.scope"),
            selectMcpOAuthScopes(listOf("custom.scope", "custom.scope"), serverMetadata)
        )
        assertEquals(
            emptyList<String>(),
            selectMcpOAuthScopes(emptyList(), serverMetadata.copy(requiredScopes = emptyList()))
        )
    }

    @Test
    fun pendingAuthorizationRoundTripsWithoutLosingPkceOrResourceState() {
        val client = McpOAuthClient()
        val restored = client.deserializePending(client.serializePending(pending))
        assertEquals(pending.state, restored.state)
        assertEquals(pending.verifier, restored.verifier)
        assertEquals(pending.redirectUri, restored.redirectUri)
        assertEquals(pending.clientId, restored.clientId)
        assertEquals(pending.resource, restored.resource)
        assertEquals(pending.scopes, restored.scopes)
        assertEquals(pending.metadata, restored.metadata)
    }

    @Test
    fun callbackWithMismatchedStateIsRejectedBeforeTokenExchange() {
        val client = McpOAuthClient()
        val callback = "com.cndrih.oreshnik://oauth/callback?code=not-a-real-code&state=attacker-state"
        assertThrows(IllegalArgumentException::class.java) {
            client.complete(pending, callback)
        }
    }

    @Test
    fun callbackWithWrongApplicationSchemeIsRejected() {
        val client = McpOAuthClient()
        val callback = "https://attacker.example.test/oauth/callback?code=fake&state=expected-state"
        assertThrows(IllegalArgumentException::class.java) {
            client.complete(pending, callback)
        }
    }
}
