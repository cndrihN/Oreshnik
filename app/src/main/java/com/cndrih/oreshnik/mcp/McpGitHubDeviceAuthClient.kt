package com.cndrih.oreshnik.mcp

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class GitHubDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
    val intervalSeconds: Int
)

sealed interface GitHubDevicePoll {
    data class Authorized(val tokens: McpOAuthTokenSet, val login: String?) : GitHubDevicePoll
    data class Pending(val intervalSeconds: Int) : GitHubDevicePoll
    data class Failed(val error: String) : GitHubDevicePoll
}

/** GitHub OAuth App Device Authorization Grant. Device Flow must be enabled in the app settings. */
class McpGitHubDeviceAuthClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(20, TimeUnit.SECONDS)
        // GitHub token/device endpoints must not redirect a request carrying OAuth secrets.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
) {
    fun requestCode(clientId: String, scopes: List<String>): GitHubDeviceCode {
        require(clientId.isNotBlank()) { "Enter your GitHub OAuth App client ID." }
        val values = linkedMapOf("client_id" to clientId)
        if (scopes.isNotEmpty()) values["scope"] = scopes.distinct().joinToString(" ")
        val json = postJson("https://github.com/login/device/code", values)
        val deviceCode = json.optString("device_code")
        val userCode = json.optString("user_code")
        val verificationUri = json.optString("verification_uri")
        require(deviceCode.isNotBlank() && userCode.isNotBlank()) {
            "GitHub did not return a device code. Check that Device Flow is enabled for this OAuth App."
        }
        val uri = java.net.URI(verificationUri)
        require(uri.scheme == "https" && uri.host?.equals("github.com", ignoreCase = true) == true) {
            "GitHub returned an unexpected verification URL."
        }
        return GitHubDeviceCode(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = verificationUri,
            expiresInSeconds = json.optInt("expires_in", 900).coerceIn(1, 3600),
            intervalSeconds = json.optInt("interval", 5).coerceAtLeast(1)
        )
    }

    fun poll(clientId: String, code: GitHubDeviceCode): GitHubDevicePoll {
        val json = postJson(
            "https://github.com/login/oauth/access_token",
            linkedMapOf(
                "client_id" to clientId,
                "device_code" to code.deviceCode,
                "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"
            )
        )
        when (val error = json.optString("error")) {
            "authorization_pending" -> return GitHubDevicePoll.Pending(code.intervalSeconds)
            "slow_down" -> return GitHubDevicePoll.Pending(json.optInt("interval", code.intervalSeconds + 5).coerceIn(1, 60))
            "access_denied" -> return GitHubDevicePoll.Failed("You denied GitHub access.")
            "expired_token", "token_expired" -> return GitHubDevicePoll.Failed("The GitHub device code expired. Start sign-in again.")
            "device_flow_disabled" -> return GitHubDevicePoll.Failed("Enable Device Flow in your GitHub OAuth App settings.")
            "incorrect_client_credentials" -> return GitHubDevicePoll.Failed("The GitHub client ID is invalid.")
            "incorrect_device_code" -> return GitHubDevicePoll.Failed("GitHub rejected the device code. Start sign-in again.")
            "unsupported_grant_type" -> return GitHubDevicePoll.Failed("GitHub rejected the Device Flow grant type.")
            else -> if (error.isNotBlank()) return GitHubDevicePoll.Failed("GitHub authorization failed: " + error.take(100))
        }
        val accessToken = json.optString("access_token")
        require(accessToken.isNotBlank()) { "GitHub authorization response did not contain an access token." }
        val expiresIn = json.optLong("expires_in", 0L).takeIf { it > 0L }
        val scopes = json.optString("scope").split(',', ' ').filter { it.isNotBlank() }.distinct()
        val tokens = McpOAuthTokenSet(
            accessToken = accessToken,
            refreshToken = json.optString("refresh_token").takeIf { it.isNotBlank() },
            expiresAtEpochMs = expiresIn?.let { System.currentTimeMillis() + it * 1000L },
            scopes = scopes,
            clientId = clientId,
            tokenEndpoint = "https://github.com/login/oauth/access_token",
            authorizationServer = "https://github.com"
        )
        return GitHubDevicePoll.Authorized(tokens, fetchLogin(accessToken))
    }

    fun refresh(current: McpOAuthTokenSet): McpOAuthTokenSet {
        val clientId = current.clientId ?: error("GitHub OAuth client ID is missing; sign in again.")
        val refreshToken = current.refreshToken ?: error("No GitHub refresh token is available; sign in again.")
        val json = postJson(
            "https://github.com/login/oauth/access_token",
            linkedMapOf(
                "client_id" to clientId,
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken
            )
        )
        json.optString("error").takeIf { it.isNotBlank() }?.let {
            error("GitHub token refresh failed: " + it.take(100))
        }
        val access = json.optString("access_token")
        require(access.isNotBlank()) { "GitHub refresh response did not contain an access token." }
        val expiresIn = json.optLong("expires_in", 0L).takeIf { it > 0L }
        return current.copy(
            accessToken = access,
            refreshToken = json.optString("refresh_token").takeIf { it.isNotBlank() } ?: refreshToken,
            expiresAtEpochMs = expiresIn?.let { System.currentTimeMillis() + it * 1000L },
            scopes = json.optString("scope").takeIf { it.isNotBlank() }?.split(',', ' ')?.filter { it.isNotBlank() } ?: current.scopes
        )
    }

    private fun fetchLogin(accessToken: String): String? {
        val request = Request.Builder().url("https://api.github.com/user")
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $accessToken")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            return JSONObject(McpHttpResponseReader.read(response, MAX_GITHUB_RESPONSE_BYTES, "GitHub API response")).optString("login")
                .takeIf { it.isNotBlank() && it != "null" }
        }
    }

    private fun postJson(url: String, values: Map<String, String>): JSONObject {
        val body = values.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            val raw = McpHttpResponseReader.read(response, MAX_GITHUB_RESPONSE_BYTES, "GitHub OAuth response")
            if (!response.isSuccessful) {
                val error = runCatching { JSONObject(raw).optString("error") }.getOrNull().orEmpty()
                throw IllegalStateException("GitHub OAuth HTTP " + response.code +
                    if (error.isNotBlank()) ": " + error.take(100) else ".")
            }
            return JSONObject(raw)
        }
    }
    private companion object {
        const val MAX_GITHUB_RESPONSE_BYTES = 64 * 1024
    }

}
