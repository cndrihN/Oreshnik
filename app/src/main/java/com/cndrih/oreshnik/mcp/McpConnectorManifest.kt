package com.cndrih.oreshnik.mcp

import org.json.JSONObject

/** Provider metadata is data: built-in and user-added connectors share this contract. */
data class McpConnectorManifest(
    val id: String,
    val name: String,
    val category: String,
    val endpoint: String,
    val transport: Transport = Transport.STREAMABLE_HTTP,
    val auth: Auth = Auth.None,
    val supportsMultipleAccounts: Boolean = true,
    val timeoutMs: Long = 30_000,
    val maxResultChars: Int = 20_000,
    val docsUrl: String? = null
) {
    enum class Transport { STREAMABLE_HTTP, SSE }
    sealed interface Auth {
        data object None : Auth
        data class Bearer(val advancedOnly: Boolean = true) : Auth
        data class Header(val headerName: String) : Auth
        data class OAuth(val registration: Registration, val clientId: String? = null, val scopes: List<String> = emptyList()) : Auth
    }
    enum class Registration { AUTO, CIMD, PRE_REGISTERED, DYNAMIC, BYO_CLIENT }
    init {
        require(id.isNotBlank() && name.isNotBlank())
        require(endpoint.startsWith("https://")) { "Connector endpoints must use HTTPS." }
        require(timeoutMs in 1_000..300_000)
        require(maxResultChars in 1_000..200_000)
    }
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name)
        .put("category", category).put("endpoint", endpoint).put("transport", transport.name)
        .put("multipleAccounts", supportsMultipleAccounts).put("timeoutMs", timeoutMs)
        .put("maxResultChars", maxResultChars).put("docsUrl", docsUrl ?: JSONObject.NULL)
}

data class McpAccount(
    val id: String, val connectorId: String, val alias: String,
    val identity: String? = null, val status: Status = Status.DISCONNECTED,
    val grantedScopes: List<String> = emptyList(), val accessTokenExpiresAtEpochMs: Long? = null,
    val isDefault: Boolean = false,
    val authMode: String = "bearer",
    val headerName: String? = null,
    val authUsername: String? = null
) {
    enum class Status { DISCONNECTED, CONNECTED, NEEDS_REAUTH, ERROR }
    init { require(id.isNotBlank() && connectorId.isNotBlank() && alias.isNotBlank()) }
}

/** Credentials are intentionally excluded from account metadata and model schemas. */
data class McpOAuthTokenSet(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAtEpochMs: Long?,
    val scopes: List<String>,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val tokenEndpoint: String? = null,
    val authorizationServer: String? = null,
    val resource: String? = null
) { init { require(accessToken.isNotBlank()) } }
