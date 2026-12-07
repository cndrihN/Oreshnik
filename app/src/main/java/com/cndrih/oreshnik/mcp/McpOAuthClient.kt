package com.cndrih.oreshnik.mcp

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import android.util.Base64
import android.content.Context

data class McpOAuthMetadata(
    val resourceMetadataUrl: String,
    val authorizationServer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String?,
    val scopesSupported: List<String>,
    val codeChallengeMethods: List<String>,
    val userInfoEndpoint: String? = null,
    val revocationEndpoint: String? = null,
    val clientIdMetadataDocumentSupported: Boolean = false,
    /** Resource URI advertised by protected-resource metadata; may be a parent URI of the MCP path. */
    val protectedResourceUri: String? = null,
    /** Scopes explicitly requested by the resource server's WWW-Authenticate challenge, if any. */
    val requiredScopes: List<String> = emptyList()
)

data class McpOAuthAuthorization(
    val authorizationUrl: String,
    val state: String,
    val verifier: String,
    val redirectUri: String,
    val metadata: McpOAuthMetadata,
    val clientId: String,
    val clientSecret: String?,
    val resource: String,
    val scopes: List<String>
)

data class McpOAuthResult(
    val tokens: McpOAuthTokenSet,
    val clientId: String,
    val authorizationServer: String,
    val tokenEndpoint: String,
    val identity: String? = null
)

/**
 * Public HTTPS Client ID Metadata Document hosted with the Oreshnik source.
 * Authorization servers should fetch it only when they advertise CIMD support.
 */
internal const val ORESHNIK_OAUTH_CLIENT_ID_METADATA_URL =
    "https://cndrihn.github.io/Oreshnik/oauth-client-metadata.json"

internal fun selectAutomaticMcpOAuthRegistration(
    metadata: McpOAuthMetadata
): McpConnectorManifest.Registration = when {
    metadata.clientIdMetadataDocumentSupported -> McpConnectorManifest.Registration.CIMD
    metadata.registrationEndpoint != null -> McpConnectorManifest.Registration.DYNAMIC
    else -> McpConnectorManifest.Registration.PRE_REGISTERED
}

internal fun selectMcpOAuthScopes(
    requestedScopes: List<String>,
    metadata: McpOAuthMetadata
): List<String> = requestedScopes.filter { it.isNotBlank() }.distinct().ifEmpty {
    // scopes_supported is only an authorization-server catalogue. Request only
    // scopes explicitly selected by the user or required by the resource challenge.
    metadata.requiredScopes.filter { it.isNotBlank() }.distinct()
}

/**
 * Extract a human-readable provider identity without treating an unverified email address
 * as an account name. This is stored as display metadata only, never as an authentication claim.
 */
internal fun mcpOAuthIdentityLabel(json: JSONObject): String? {
    fun value(key: String): String? = json.optString(key)
        .replace(Regex("[\\u0000-\\u001F]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .takeIf { it.isNotBlank() && it != "null" }
        ?.take(120)

    val displayName = value("name")
        ?: listOfNotNull(value("given_name"), value("family_name"))
            .joinToString(" ")
            .takeIf { it.isNotBlank() }
    val identity = displayName
        ?: value("preferred_username")
        ?: value("login")
        ?: value("username")
        ?: if (json.optBoolean("email_verified", false)) value("email") else null
    return identity?.takeIf { it.isNotBlank() }
}

/**
 * OAuth 2.1 authorization client for remote MCP resource servers.
 *
 * Network calls are synchronous by design; callers must invoke these methods from
 * Dispatchers.IO. PKCE S256 and RFC 8707 resource indicators are mandatory.
 */
class McpOAuthClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)
        .build(),
    private val context: Context? = null
) {
    // Public metadata endpoints commonly redirect to their canonical well-known URL.
    // Token exchange and registration POSTs deliberately keep the no-redirect client above.
    private val metadataHttp = http.newBuilder().followRedirects(true).followSslRedirects(true).build()
    fun begin(
        profile: McpServerProfile,
        registration: McpConnectorManifest.Registration,
        suppliedClientId: String?,
        clientSecret: String?,
        requestedScopes: List<String>,
        redirectUri: String
    ): McpOAuthAuthorization {
        require(isHttpsUrl(profile.endpoint)) { "OAuth requires a valid HTTPS MCP resource without user-info or fragments." }
        require(redirectUri.startsWith("com.cndrih.oreshnik://")) { "Unexpected OAuth redirect URI." }
        val metadata = discover(profile.endpoint)
        val protectedResource = metadata.protectedResourceUri ?: profile.endpoint
        require(metadata.codeChallengeMethods.contains("S256")) {
            "The authorization server does not advertise PKCE S256; refusing an insecure OAuth flow."
        }
        // Request only scopes explicitly chosen by the user or required by the protected
        // resource challenge. scopes_supported is a catalogue, not a request for every scope.
        val selectedScopes = selectMcpOAuthScopes(requestedScopes, metadata)
        val clientId = when (registration) {
            McpConnectorManifest.Registration.AUTO -> when (selectAutomaticMcpOAuthRegistration(metadata)) {
                McpConnectorManifest.Registration.CIMD -> ORESHNIK_OAUTH_CLIENT_ID_METADATA_URL
                McpConnectorManifest.Registration.DYNAMIC ->
                    registerClient(metadata, redirectUri, selectedScopes)
                else -> error(
                    "This authorization server offers neither Client ID Metadata Documents nor dynamic client registration. " +
                        "Register an OAuth client with the provider, then choose 'OAuth · registered client ID'."
                )
            }
            McpConnectorManifest.Registration.DYNAMIC -> registerClient(metadata, redirectUri, selectedScopes)
            McpConnectorManifest.Registration.CIMD -> {
                val id = suppliedClientId.orEmpty()
                require(isHttpsUrl(id)) { "Client ID Metadata Document must be a valid HTTPS URL." }
                id
            }
            McpConnectorManifest.Registration.PRE_REGISTERED,
            McpConnectorManifest.Registration.BYO_CLIENT -> suppliedClientId.orEmpty().also {
                require(it.isNotBlank()) { "Enter the OAuth client ID supplied by your provider." }
            }
        }
        val verifier = randomUrlSafe(32)
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )
        val state = randomUrlSafe(24)
        val query = linkedMapOf(
            "response_type" to "code",
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "state" to state,
            "resource" to protectedResource
        )
        if (selectedScopes.isNotEmpty()) query["scope"] = selectedScopes.joinToString(" ")
        // Make the account chooser explicit for Google accounts. Request offline consent so
        // a Google Workspace MCP account can refresh access after the short-lived access token expires.
        if (metadata.authorizationEndpoint.contains("accounts.google.com", ignoreCase = true) ||
            metadata.authorizationServer.contains("accounts.google.com", ignoreCase = true)) {
            query["access_type"] = "offline"
            query["prompt"] = "consent select_account"
        }
        return McpOAuthAuthorization(
            authorizationUrl = appendQuery(metadata.authorizationEndpoint, query),
            state = state,
            verifier = verifier,
            redirectUri = redirectUri,
            metadata = metadata,
            clientId = clientId,
            clientSecret = clientSecret?.takeIf { it.isNotBlank() },
            resource = protectedResource,
            scopes = selectedScopes
        )
    }

    fun complete(pending: McpOAuthAuthorization, callbackUri: String): McpOAuthResult {
        val callback = URI(callbackUri)
        require(callback.scheme == "com.cndrih.oreshnik" && callback.host == "oauth" && callback.path == "/callback") {
            "OAuth callback URI is not for this application."
        }
        val values = parseQuery(callback.rawQuery.orEmpty())
        require(values["state"] == pending.state) { "OAuth state validation failed. Start sign-in again." }
        values["error"]?.let { error ->
            if (error.equals("invalid_client", ignoreCase = true)) {
                invalidateDynamicClient(pending.metadata, pending.redirectUri, pending.clientId, pending.scopes)
            }
            throw IllegalStateException("Provider authorization failed: " + error.take(120))
        }
        values["iss"]?.takeIf { it.isNotBlank() }?.let { responseIssuer ->
            require(canonicalResource(responseIssuer) == canonicalResource(pending.metadata.authorizationServer)) {
                "OAuth authorization response issuer did not match the discovered authorization server."
            }
        }
        val code = values["code"].orEmpty()
        require(code.isNotBlank()) { "OAuth callback did not contain an authorization code." }
        val form = linkedMapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to pending.clientId,
            "redirect_uri" to pending.redirectUri,
            "code_verifier" to pending.verifier,
            "resource" to pending.resource
        )
        pending.clientSecret?.let { form["client_secret"] = it }
        val json = try {
            postForm(pending.metadata.tokenEndpoint, form)
        } catch (error: Exception) {
            if (error.message.orEmpty().contains("invalid_client", ignoreCase = true)) {
                invalidateDynamicClient(pending.metadata, pending.redirectUri, pending.clientId, pending.scopes)
            }
            throw error
        }
        val tokens = tokensFrom(json, pending.scopes).copy(resource = pending.resource)
        val identity = pending.metadata.userInfoEndpoint?.let { endpoint ->
            runCatching { fetchIdentity(endpoint, tokens.accessToken) }.getOrNull()
        }
        return McpOAuthResult(
            tokens = tokens,
            clientId = pending.clientId,
            authorizationServer = pending.metadata.authorizationServer,
            tokenEndpoint = pending.metadata.tokenEndpoint,
            identity = identity
        )
    }

    /** Best-effort RFC 7009 revocation. Returns false when the server does not advertise revocation. */
    fun revoke(current: McpOAuthTokenSet, resource: String): Boolean {
        val endpoint = discover(resource).revocationEndpoint ?: return false
        val clientId = current.clientId ?: return false
        val tokens = listOfNotNull(current.refreshToken, current.accessToken).distinct()
        for (value in tokens) {
            val values = linkedMapOf(
                "token" to value,
                "client_id" to clientId,
                "token_type_hint" to if (value == current.refreshToken) "refresh_token" else "access_token"
            )
            current.clientSecret?.let { values["client_secret"] = it }
            val body = values.entries.joinToString("&") { encode(it.key) + "=" + encode(it.value) }
            val request = Request.Builder().url(endpoint)
                .header("Accept", "application/json")
                .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("OAuth token revocation failed (HTTP " + response.code + ").")
                }
            }
        }
        return true
    }

    fun refresh(
        current: McpOAuthTokenSet,
        resource: String
    ): McpOAuthTokenSet {
        val endpoint = current.tokenEndpoint ?: error("OAuth token endpoint is missing; reconnect this account.")
        val clientId = current.clientId ?: error("OAuth client ID is missing; reconnect this account.")
        val refresh = current.refreshToken ?: error("No refresh token is available; reconnect this account.")
        val protectedResource = current.resource ?: resource
        val form = linkedMapOf(
            "grant_type" to "refresh_token",
            "refresh_token" to refresh,
            "client_id" to clientId,
            "resource" to protectedResource
        )
        current.clientSecret?.let { form["client_secret"] = it }
        val json = postForm(endpoint, form)
        val updated = tokensFrom(json, current.scopes)
        return updated.copy(
            refreshToken = updated.refreshToken ?: current.refreshToken,
            clientId = clientId,
            clientSecret = current.clientSecret,
            tokenEndpoint = endpoint,
            authorizationServer = current.authorizationServer,
            resource = protectedResource
        )
    }

    fun discover(resource: String): McpOAuthMetadata {
        val parsed = URI(resource)
        require(isHttpsUrl(resource)) { "MCP OAuth resource must be a valid HTTPS URL without user-info or fragments." }
        val origin = parsed.scheme + "://" + parsed.rawAuthority
        val path = parsed.rawPath.orEmpty().trim('/')
        var metadataUrl: String? = null
        var challengeScopes: List<String> = emptyList()
        // Probe the protected MCP endpoint with initialize so an HTTP 401 can
        // advertise the RFC 9728 resource_metadata URL even when GET is unsupported.
        val probePayload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "oauth-discovery")
            .put("method", "initialize")
            .put("params", JSONObject()
                .put("protocolVersion", "2025-03-26")
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "Oreshnik").put("version", "0.1.1")))
        val probe = Request.Builder().url(resource)
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", "2025-03-26")
            .post(probePayload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        runCatching {
            http.newCall(probe).execute().use { response ->
                val header = response.headers.values("WWW-Authenticate").joinToString(",")
                val match = Regex("resource_metadata\\s*=\\s*\"?([^\", ]+)", RegexOption.IGNORE_CASE).find(header)
                metadataUrl = match?.groupValues?.getOrNull(1)
                val quotedScope = Regex("scope\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(header)
                val plainScope = Regex("scope\\s*=\\s*([^,\\s]+)", RegexOption.IGNORE_CASE).find(header)
                challengeScopes = (quotedScope?.groupValues?.getOrNull(1) ?: plainScope?.groupValues?.getOrNull(1))
                    .orEmpty().split(' ', ',').filter { it.isNotBlank() }.distinct()
            }
        }
        val candidates = buildList {
            metadataUrl?.let { add(it) }
            if (path.isNotBlank()) add(origin + "/.well-known/oauth-protected-resource/" + path)
            add(origin + "/.well-known/oauth-protected-resource")
        }.distinct()
        var resourceJson: JSONObject? = null
        var selectedUrl = ""
        for (candidate in candidates) {
            val parsedUrl = runCatching { URI(candidate) }.getOrNull() ?: continue
            if (parsedUrl.scheme != "https" || parsedUrl.host.isNullOrBlank()) continue
            val result = runCatching { getJson(candidate) }.getOrNull() ?: continue
            val servers = result.optJSONArray("authorization_servers")
            if (servers != null && servers.length() > 0) {
                resourceJson = result
                selectedUrl = candidate
                break
            }
        }
        val resourceDocument = resourceJson
            ?: throw IllegalStateException("The MCP server did not publish OAuth protected-resource metadata. Add a bearer token or use provider-specific authentication.")
        val advertisedResource = resourceDocument.optString("resource")
        val protectedResource = advertisedResource.takeIf { it.isNotBlank() } ?: resource
        if (advertisedResource.isNotBlank()) {
            require(isProtectedResourceMatch(advertisedResource, resource)) {
                "The protected-resource metadata does not identify this MCP endpoint; refusing cross-resource authorization."
            }
        }
        val servers = resourceDocument.optJSONArray("authorization_servers") ?: JSONArray()
        val issuer = (0 until servers.length()).map { servers.optString(it) }
            .firstOrNull { isHttpsUrl(it) }
            ?: error("The MCP resource metadata did not contain a valid HTTPS authorization server.")
        val issuerUri = URI(issuer)
        val authOrigin = issuerUri.scheme + "://" + issuerUri.rawAuthority
        val issuerPath = issuerUri.rawPath.orEmpty().trim('/')
        val oauthMetadataUrls = buildList {
            add(authOrigin + "/.well-known/oauth-authorization-server" +
                if (issuerPath.isNotBlank()) "/" + issuerPath else "")
            add(issuer.trimEnd('/') + "/.well-known/openid-configuration")
        }.distinct()
        var authDocument: JSONObject? = null
        for (candidate in oauthMetadataUrls) {
            authDocument = runCatching { getJson(candidate) }.getOrNull()
            if (authDocument != null) break
        }
        val auth = authDocument ?: error("Unable to discover OAuth authorization-server metadata for " + issuer)
        val metadataIssuer = auth.optString("issuer")
        require(metadataIssuer.isNotBlank() && canonicalResource(metadataIssuer) == canonicalResource(issuer)) {
            "The OAuth authorization-server metadata issuer does not match the advertised issuer."
        }
        val authorization = auth.optString("authorization_endpoint")
        val token = auth.optString("token_endpoint")
        require(isHttpsUrl(authorization) && isHttpsUrl(token)) {
            "OAuth metadata must advertise HTTPS authorization and token endpoints."
        }
        val methods = auth.optJSONArray("code_challenge_methods_supported")?.let { a ->
            (0 until a.length()).map { a.optString(it) }
        }.orEmpty()
        val scopes = auth.optJSONArray("scopes_supported")?.let { a ->
            (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
        }.orEmpty()
        return McpOAuthMetadata(
            resourceMetadataUrl = selectedUrl,
            authorizationServer = issuer,
            authorizationEndpoint = authorization,
            tokenEndpoint = token,
            registrationEndpoint = auth.optString("registration_endpoint").takeIf { isHttpsUrl(it) },
            scopesSupported = scopes,
            codeChallengeMethods = methods,
            userInfoEndpoint = auth.optString("userinfo_endpoint").takeIf { isHttpsUrl(it) },
            revocationEndpoint = auth.optString("revocation_endpoint").takeIf { isHttpsUrl(it) },
            clientIdMetadataDocumentSupported = auth.optBoolean("client_id_metadata_document_supported", false),
            protectedResourceUri = protectedResource,
            requiredScopes = challengeScopes
        )
    }

    fun serializePending(pending: McpOAuthAuthorization): String {
        val m = pending.metadata
        return JSONObject()
            .put("authorizationUrl", pending.authorizationUrl)
            .put("state", pending.state)
            .put("verifier", pending.verifier)
            .put("redirectUri", pending.redirectUri)
            .put("clientId", pending.clientId)
            .put("clientSecret", pending.clientSecret ?: JSONObject.NULL)
            .put("resource", pending.resource)
            .put("scopes", JSONArray(pending.scopes))
            .put("metadata", JSONObject()
                .put("resourceMetadataUrl", m.resourceMetadataUrl)
                .put("authorizationServer", m.authorizationServer)
                .put("authorizationEndpoint", m.authorizationEndpoint)
                .put("tokenEndpoint", m.tokenEndpoint)
                .put("registrationEndpoint", m.registrationEndpoint ?: JSONObject.NULL)
                .put("scopesSupported", JSONArray(m.scopesSupported))
                .put("codeChallengeMethods", JSONArray(m.codeChallengeMethods))
                .put("userInfoEndpoint", m.userInfoEndpoint ?: JSONObject.NULL)
                .put("revocationEndpoint", m.revocationEndpoint ?: JSONObject.NULL)
                .put("clientIdMetadataDocumentSupported", m.clientIdMetadataDocumentSupported)
                .put("protectedResourceUri", m.protectedResourceUri ?: JSONObject.NULL)
                .put("requiredScopes", JSONArray(m.requiredScopes)))
            .toString()
    }

    fun deserializePending(raw: String): McpOAuthAuthorization {
        val o = JSONObject(raw)
        val m = o.getJSONObject("metadata")
        fun strings(value: JSONArray?): List<String> =
            value?.let { array -> (0 until array.length()).map { array.optString(it) } } ?: emptyList()
        return McpOAuthAuthorization(
            authorizationUrl = o.getString("authorizationUrl"),
            state = o.getString("state"),
            verifier = o.getString("verifier"),
            redirectUri = o.getString("redirectUri"),
            metadata = McpOAuthMetadata(
                resourceMetadataUrl = m.getString("resourceMetadataUrl"),
                authorizationServer = m.getString("authorizationServer"),
                authorizationEndpoint = m.getString("authorizationEndpoint"),
                tokenEndpoint = m.getString("tokenEndpoint"),
                registrationEndpoint = m.optString("registrationEndpoint").takeIf { it.isNotBlank() && it != "null" },
                scopesSupported = strings(m.optJSONArray("scopesSupported")),
                codeChallengeMethods = strings(m.optJSONArray("codeChallengeMethods")),
                userInfoEndpoint = m.optString("userInfoEndpoint").takeIf { isHttpsUrl(it) },
                revocationEndpoint = m.optString("revocationEndpoint").takeIf { isHttpsUrl(it) },
                clientIdMetadataDocumentSupported = m.optBoolean("clientIdMetadataDocumentSupported", false),
                protectedResourceUri = m.optString("protectedResourceUri").takeIf { it.isNotBlank() && it != "null" },
                requiredScopes = strings(m.optJSONArray("requiredScopes"))
            ),
            clientId = o.getString("clientId"),
            clientSecret = o.optString("clientSecret").takeIf { it.isNotBlank() && it != "null" },
            resource = o.getString("resource"),
            scopes = strings(o.optJSONArray("scopes"))
        )
    }

    private fun registerClient(
        metadata: McpOAuthMetadata,
        redirectUri: String,
        scopes: List<String>
    ): String {
        val endpoint = metadata.registrationEndpoint
            ?: error("This authorization server does not support dynamic client registration. Supply a pre-registered OAuth client ID.")
        val scopeKey = scopes.filter { it.isNotBlank() }.distinct().sorted().joinToString(" ")
        val cacheKey = metadata.authorizationServer + "\u0000" + endpoint + "\u0000" + redirectUri + "\u0000" + scopeKey
        val storageKey = "client_" + MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val preferences = context?.getSharedPreferences("mcp_oauth_registration_v1", Context.MODE_PRIVATE)
        val registrationLock = dynamicClientRegistrationLocks.computeIfAbsent(cacheKey) { Any() }
        synchronized(registrationLock) {
            dynamicClientIds[cacheKey]?.let { return it }
            preferences?.getString(storageKey, null)?.takeIf { it.isNotBlank() }?.let { cached ->
                dynamicClientIds[cacheKey] = cached
                return cached
            }
            val document = JSONObject()
                .put("client_name", "Oreshnik Android")
                .put("application_type", "native")
                .put("redirect_uris", JSONArray().put(redirectUri))
                .put("grant_types", JSONArray().put("authorization_code").put("refresh_token"))
                .put("response_types", JSONArray().put("code"))
                .put("token_endpoint_auth_method", "none")
            if (scopes.isNotEmpty()) document.put("scope", scopes.joinToString(" "))
            val request = Request.Builder().url(endpoint)
                .header("Accept", "application/json")
                .post(document.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("OAuth client registration failed (HTTP " + response.code + ").")
                val registered = JSONObject(McpHttpResponseReader.read(response, MAX_AUTH_RESPONSE_BYTES, "OAuth registration response"))
                val clientId = registered.optString("client_id").takeIf { it.isNotBlank() }
                    ?: error("OAuth registration response did not contain a client_id.")
                dynamicClientIds[cacheKey] = clientId
                // Client IDs are public identifiers. Persist by issuer + registration endpoint + redirect URI.
                preferences?.edit()?.putString(storageKey, clientId)?.apply()
                return clientId
            }
        }
    }
    private fun invalidateDynamicClient(
        metadata: McpOAuthMetadata,
        redirectUri: String,
        clientId: String,
        scopes: List<String>
    ) {
        val endpoint = metadata.registrationEndpoint ?: return
        val scopeKey = scopes.filter { it.isNotBlank() }.distinct().sorted().joinToString(" ")
        val cacheKey = metadata.authorizationServer + "\u0000" + endpoint + "\u0000" + redirectUri + "\u0000" + scopeKey
        val storageKey = "client_" + MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val registrationLock = dynamicClientRegistrationLocks.computeIfAbsent(cacheKey) { Any() }
        synchronized(registrationLock) {
            if (dynamicClientIds[cacheKey] == clientId) dynamicClientIds.remove(cacheKey)
            val preferences = context?.getSharedPreferences("mcp_oauth_registration_v1", Context.MODE_PRIVATE)
            if (preferences?.getString(storageKey, null) == clientId) {
                preferences.edit().remove(storageKey).commit()
            }
        }
    }

    private fun fetchIdentity(url: String, accessToken: String): String? {
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $accessToken")
            .get().build()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val json = JSONObject(McpHttpResponseReader.read(response, MAX_AUTH_RESPONSE_BYTES, "OAuth identity response"))
            mcpOAuthIdentityLabel(json)
        }
    }

    private fun getJson(url: String): JSONObject {
        val request = Request.Builder().url(url).header("Accept", "application/json").get().build()
        metadataHttp.newCall(request).execute().use { response ->
            if (!response.request.url.isHttps) {
                throw IllegalStateException("OAuth metadata redirects must remain on HTTPS.")
            }
            if (!response.isSuccessful) throw IllegalStateException("Metadata HTTP " + response.code)
            return JSONObject(McpHttpResponseReader.read(response, MAX_AUTH_RESPONSE_BYTES, "OAuth metadata response"))
        }
    }

    private fun postForm(url: String, values: Map<String, String>): JSONObject {
        val body = values.entries.joinToString("&") {
            encode(it.key) + "=" + encode(it.value)
        }
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            val responseText = McpHttpResponseReader.read(response, MAX_AUTH_RESPONSE_BYTES, "OAuth token response")
            if (!response.isSuccessful) {
                val errorBody = runCatching { JSONObject(responseText) }.getOrNull()
                val errorCode = errorBody?.optString("error").orEmpty()
                val description = errorBody?.optString("error_description").orEmpty()
                val detail = listOf(errorCode, description).filter { it.isNotBlank() }.joinToString(": ").take(180)
                throw IllegalStateException("OAuth token exchange failed (HTTP " + response.code + ")" +
                    if (detail.isNotBlank()) ": " + detail else ".")
            }
            return JSONObject(responseText)
        }
    }

    private fun tokensFrom(json: JSONObject, fallbackScopes: List<String>): McpOAuthTokenSet {
        val access = json.optString("access_token")
        require(access.isNotBlank()) { "OAuth token response did not contain an access token." }
        val expiry = if (json.has("expires_in")) System.currentTimeMillis() + json.optLong("expires_in").coerceAtLeast(0L) * 1000L else null
        val scopes = json.optString("scope").takeIf { it.isNotBlank() }?.split(' ') ?: fallbackScopes
        return McpOAuthTokenSet(
            accessToken = access,
            refreshToken = json.optString("refresh_token").takeIf { it.isNotBlank() },
            expiresAtEpochMs = expiry,
            scopes = scopes
        )
    }

    private fun appendQuery(url: String, params: Map<String, String>): String =
        url + (if (url.contains("?")) "&" else "?") +
            params.entries.joinToString("&") { encode(it.key) + "=" + encode(it.value) }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun parseQuery(raw: String): Map<String, String> = raw.split("&")
        .filter { it.isNotBlank() }
        .associate {
            val parts = it.split("=", limit = 2)
            java.net.URLDecoder.decode(parts[0], "UTF-8") to
                java.net.URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
        }

    private fun isHttpsUrl(value: String): Boolean =
        runCatching {
            URI(value).let {
                it.scheme.equals("https", ignoreCase = true) &&
                    !it.host.isNullOrBlank() && it.userInfo == null && it.fragment == null
            }
        }.getOrDefault(false)

    private fun isProtectedResourceMatch(advertised: String, endpoint: String): Boolean = runCatching {
        val base = URI(advertised)
        val target = URI(endpoint)
        fun effectivePort(uri: URI): Int = if (uri.port == 443) -1 else uri.port
        val sameOrigin = base.scheme.equals("https", ignoreCase = true) &&
            target.scheme.equals("https", ignoreCase = true) &&
            base.host.equals(target.host, ignoreCase = true) &&
            effectivePort(base) == effectivePort(target) &&
            base.userInfo == null && target.userInfo == null &&
            base.fragment == null && target.fragment == null &&
            base.rawQuery == null && target.rawQuery == null
        val basePath = base.path.orEmpty().trimEnd('/')
        val targetPath = target.path.orEmpty().trimEnd('/')
        sameOrigin && (basePath.isEmpty() || targetPath == basePath || targetPath.startsWith("$basePath/"))
    }.getOrDefault(false)

    private fun canonicalResource(value: String): String = runCatching {
        URI(value).let { uri ->
            require(uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null)
            val port = if (uri.port == 443) -1 else uri.port
            URI("https", uri.userInfo, uri.host.lowercase(), port,
                uri.path, uri.query, null).toASCIIString()
        }
    }.getOrDefault(value)

    private fun randomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
    private companion object {
        private val dynamicClientIds = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val dynamicClientRegistrationLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
        const val MAX_AUTH_RESPONSE_BYTES = 64 * 1024
    }

}
