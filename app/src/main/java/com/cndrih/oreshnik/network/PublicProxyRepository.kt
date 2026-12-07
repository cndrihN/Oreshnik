package com.cndrih.oreshnik.network

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.data.ApiKeyVault
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Credentials
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.InetAddress
import java.net.Inet6Address
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private fun proxyCredentialProfile(endpoint: String): String =
    "proxy_" + MessageDigest.getInstance("SHA-256")
        .digest(endpoint.toByteArray(Charsets.UTF_8))
        .take(12).joinToString("") { "%02x".format(it) }

private fun proxyAuthPreferenceKey(endpoint: String): String = "proxy_auth_" + proxyCredentialProfile(endpoint)

/** Never classify hostnames by IPv6 prefix; only literal private/loopback addresses bypass the proxy. */
internal fun isLocalProxyDestinationHost(rawHost: String): Boolean {
    val host = rawHost.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
    if (host.isBlank() || host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
    fun isLocalIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 100 && b in 64..127)
    }
    if (!host.contains(':')) return isLocalIpv4(host)
    if (host.startsWith("::ffff:127.")) return true
    val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress) return true
    if (address is Inet6Address) {
        val first = address.address.firstOrNull()?.toInt()?.and(0xff) ?: return false
        return (first and 0xfe) == 0xfc
    }
    return address.isSiteLocalAddress
}

data class PublicProxyServer(
    val url: String,
    val protocol: String,
    val country: String,
    val latencyMs: Int,
    val anonymity: String,
    val checkedAt: String,
    val status: String = "live",
    val exitIp: String = ""
)

/** Discovers recently checked public proxies and verifies a candidate from this device before activation. */
class PublicProxyRepository(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("public_proxy_settings", Context.MODE_PRIVATE)
    private val credentialVault = ApiKeyVault(appContext)
    private val directClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun cached(): List<PublicProxyServer> = runCatching {
        val array = JSONArray(prefs.getString("servers_json", "[]"))
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            PublicProxyServer(
                url = o.optString("url"), protocol = o.optString("protocol"),
                country = o.optString("country"), latencyMs = o.optInt("latencyMs"),
                anonymity = o.optString("anonymity"), checkedAt = o.optString("checkedAt"),
                status = o.optString("status", "live"), exitIp = o.optString("exitIp")
            ).takeIf { it.url.isNotBlank() }
        }
    }.getOrDefault(emptyList())

    fun selectedUrl(): String = prefs.getString("selected_url", "").orEmpty()
    fun credentials(): Pair<String, String> = credentialsFor(selectedUrl())
    fun isEnabled(): Boolean = prefs.getBoolean("enabled", false)
    fun setEnabled(enabled: Boolean) { prefs.edit().putBoolean("enabled", enabled).apply() }

    /** Routing method is configuration only; its runtime switch lives in Add to chat. */
    fun routingMode(): String = prefs.getString("routing_mode", ROUTE_APP_PROXY)
        ?.takeIf { it == ROUTE_APP_PROXY || it == ROUTE_FULL_DEVICE_VPN } ?: ROUTE_APP_PROXY
    fun setRoutingMode(mode: String) {
        require(mode == ROUTE_APP_PROXY || mode == ROUTE_FULL_DEVICE_VPN) { "Unsupported proxy routing mode." }
        prefs.edit().putString("routing_mode", mode).apply()
    }
    fun select(url: String) {
        // A newly selected endpoint is untrusted until it has been tested on this device.
        // Keep encrypted custom credentials when switching to public endpoints.
        // Authentication is scoped to the exact saved custom endpoint.
        prefs.edit().putString("selected_url", url).putBoolean("enabled", false).apply()
    }

    /** Adds a user-managed HTTP or SOCKS5 endpoint; it must still pass the on-device HTTPS test. */
    fun addCustomEndpoint(rawUrl: String, username: String = "", password: String = ""): PublicProxyServer {
        val parsed = URI(rawUrl.trim())
        val scheme = parsed.scheme?.lowercase()
        require(scheme in setOf("http", "socks5")) { "Use an http:// or socks5:// proxy URL." }
        require(parsed.userInfo.isNullOrBlank()) { "Enter proxy credentials in the separate username/password fields." }
        val host = parsed.host?.takeIf { it.isNotBlank() } ?: error("Proxy host is missing.")
        val port = parsed.port.takeIf { it in 1..65535 } ?: error("Proxy port must be between 1 and 65535.")
        val normalized = "$scheme://$host:$port"
        val server = PublicProxyServer(
            url = normalized,
            protocol = if (scheme == "socks5") "SOCKS5" else "HTTP",
            country = "Custom",
            latencyMs = -1,
            anonymity = "user supplied",
            checkedAt = "",
            status = "custom-not-tested"
        )
        val all = cached().associateBy { it.url }.toMutableMap()
        all[normalized] = server
        val json = JSONArray()
        all.values.forEach { item ->
            json.put(JSONObject().put("url", item.url).put("protocol", item.protocol).put("country", item.country)
                .put("latencyMs", item.latencyMs).put("anonymity", item.anonymity).put("checkedAt", item.checkedAt)
                .put("status", item.status).put("exitIp", item.exitIp))
        }
        require(username.isBlank() == password.isBlank()) { "Enter both a proxy username and password, or leave both blank." }
        // Preserve credentials for older custom endpoints before replacing the legacy slot.
        val previousCustom = prefs.getString("custom_url", "").orEmpty()
        val customUrls = prefs.getStringSet(KEY_CUSTOM_URLS, emptySet()).orEmpty().toMutableSet()
        if (previousCustom.isNotBlank()) {
            customUrls.add(previousCustom)
            if (previousCustom != normalized) {
                val oldCredentials = credentialsFor(previousCustom)
                if (oldCredentials.first.isNotBlank() || oldCredentials.second.isNotBlank()) {
                    val oldProfile = proxyCredentialProfile(previousCustom)
                    credentialVault.save(oldCredentials.first, "${oldProfile}_username")
                    credentialVault.save(oldCredentials.second, "${oldProfile}_password")
                    prefs.edit().putBoolean(proxyAuthPreferenceKey(previousCustom), true).apply()
                    OreshnikProxyAuthenticator.cacheCredentials(previousCustom, oldCredentials)
                }
            }
        }
        customUrls.add(normalized)
        val profile = proxyCredentialProfile(normalized)
        credentialVault.save(username, "${profile}_username")
        credentialVault.save(password, "${profile}_password")
        prefs.edit().putString("servers_json", json.toString())
            .putString("selected_url", normalized)
            .putString("custom_url", normalized)
            .putStringSet(KEY_CUSTOM_URLS, customUrls)
            .putBoolean(proxyAuthPreferenceKey(normalized), username.isNotBlank())
            .putBoolean("enabled", false)
            .apply()
        OreshnikProxyAuthenticator.cacheCredentials(normalized, username to password)
        return server
    }

    fun refresh(): List<PublicProxyServer> {
        val previous = cached()
        val collected = linkedMapOf<String, PublicProxyServer>()
        val successfulProtocols = mutableSetOf<String>()
        listOf("http", "socks5").forEach { protocol ->
            try {
                val url = "https://proxycheck.app/api/v1/public-proxies?protocol=$protocol&fresh_minutes=30&quality=full&sort=latency_asc&limit=100"
                val request = Request.Builder().url(url).header("Accept", "application/json").build()
                directClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("Proxy directory returned HTTP ${response.code}")
                    val root = JSONObject(response.body?.string().orEmpty())
                    val items = root.optJSONArray("items") ?: JSONArray()
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        if (!item.optString("status").equals("live", true)) continue
                        val raw = item.optString("proxy_norm")
                        val parsed = runCatching { URI(raw) }.getOrNull() ?: continue
                        val host = parsed.host ?: continue
                        val port = parsed.port
                        if (port !in 1..65535 || host.isBlank()) continue
                        val scheme = parsed.scheme?.lowercase() ?: protocol
                        if (scheme !in setOf("http", "https", "socks5")) continue
                        val normalized = "${if (scheme == "https") "http" else scheme}://$host:$port"
                        collected.putIfAbsent(normalized, PublicProxyServer(
                            url = normalized,
                            protocol = if (scheme == "socks5") "SOCKS5" else "HTTP",
                            country = item.optString("country", "—"),
                            latencyMs = item.optInt("ttfb_ms", item.optInt("connect_ms", -1)),
                            anonymity = item.optString("anonymity", "unknown"),
                            checkedAt = item.optString("checked_at"),
                            status = "listed-live"
                        ))
                    }
                }
                successfulProtocols += protocol
            } catch (error: Exception) {
                AppFileLogger.warn("Proxy", "Could not refresh $protocol proxy directory; cached entries are retained", error)
            }
        }
        previous.filter { server ->
            val protocol = if (server.protocol.equals("SOCKS5", true)) "socks5" else "http"
            protocol !in successfulProtocols
        }.forEach { collected.putIfAbsent(it.url, it) }
        previous.filter { it.country == "Custom" }.forEach { collected.putIfAbsent(it.url, it) }
        if (successfulProtocols.isEmpty()) {
            AppFileLogger.warn("Proxy", "Both public proxy directory requests failed; returning cached candidates")
            return previous
        }
        val result = collected.values.sortedWith(compareBy<PublicProxyServer> { if (it.country == "Custom") -1 else if (it.latencyMs < 0) Int.MAX_VALUE else it.latencyMs })
            .take(150)
        val json = JSONArray()
        result.forEach { p ->
            json.put(JSONObject().put("url", p.url).put("protocol", p.protocol).put("country", p.country)
                .put("latencyMs", p.latencyMs).put("anonymity", p.anonymity).put("checkedAt", p.checkedAt)
                .put("status", p.status).put("exitIp", p.exitIp))
        }
        prefs.edit().putString("servers_json", json.toString())
            .putLong("last_refresh", System.currentTimeMillis()).apply()
        AppFileLogger.info("Proxy", "Refreshed public proxy directory: ${result.size} candidates")
        return result
    }

    /** A server is considered usable only after an HTTPS request succeeds through it on this device. */
    fun test(server: PublicProxyServer): PublicProxyServer {
        val parsed = URI(server.url)
        val type = if (parsed.scheme.equals("socks5", true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
        val started = System.nanoTime()
        if (type == Proxy.Type.SOCKS) {
            val (username, password) = credentialsFor(server.url)
            val exitIp = testSocks5(server, username, password)
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).toInt()
            val verified = server.copy(latencyMs = elapsed, status = "verified-on-device", exitIp = exitIp)
            updateCached(verified)
            AppFileLogger.info("Proxy", "SOCKS5 proxy verified on device: latencyMs=$elapsed")
            return verified
        }
        val proxy = Proxy(type, InetSocketAddress(parsed.host, parsed.port))
        val client = OkHttpClient.Builder().proxy(proxy)
            .proxyAuthenticator { _, response ->
                val (username, password) = credentialsFor(server.url)
                if (username.isBlank()) null
                else if (response.request.header("Proxy-Authorization") != null) null
                else response.request.newBuilder()
                    .header("Proxy-Authorization", Credentials.basic(username, password))
                    .build()
            }
            .connectTimeout(7, TimeUnit.SECONDS).readTimeout(7, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS).build()
        val request = Request.Builder().url("https://api.ipify.org?format=json").get().build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Proxy check returned HTTP ${response.code}")
            val body = JSONObject(response.body?.string().orEmpty())
            val exitIp = body.optString("ip")
            require(exitIp.matches(Regex("[0-9a-fA-F:.]{3,45}"))) { "Proxy did not return a valid exit IP" }
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).toInt()
            val verified = server.copy(latencyMs = elapsed, status = "verified-on-device", exitIp = exitIp)
            updateCached(verified)
            AppFileLogger.info("Proxy", "Public proxy verified on device: protocol=${server.protocol}, latencyMs=$elapsed")
            verified
        }
    }

    private fun updateCached(server: PublicProxyServer) {
        val all = cached().associateBy { it.url }.toMutableMap()
        all[server.url] = server
        val json = JSONArray()
        all.values.forEach { p ->
            json.put(JSONObject().put("url", p.url).put("protocol", p.protocol).put("country", p.country)
                .put("latencyMs", p.latencyMs).put("anonymity", p.anonymity).put("checkedAt", p.checkedAt)
                .put("status", p.status).put("exitIp", p.exitIp))
        }
        prefs.edit().putString("servers_json", json.toString()).apply()
    }

    fun lastRefreshMillis(): Long = prefs.getLong("last_refresh", 0L)

    private fun credentialsFor(serverUrl: String): Pair<String, String> {
        val customUrls = prefs.getStringSet(KEY_CUSTOM_URLS, emptySet()).orEmpty()
        val legacyCustom = prefs.getString("custom_url", "").orEmpty()
        if (serverUrl.isBlank() || (serverUrl !in customUrls && serverUrl != legacyCustom)) return "" to ""
        val profile = proxyCredentialProfile(serverUrl)
        val username = runCatching { credentialVault.read("${profile}_username") }.getOrDefault("")
        val password = runCatching { credentialVault.read("${profile}_password") }.getOrDefault("")
        if (username.isNotBlank() || password.isNotBlank()) return username to password
        return if (serverUrl == legacyCustom) {
            runCatching { credentialVault.read(PROXY_USERNAME_KEY) }.getOrDefault("") to
                runCatching { credentialVault.read(PROXY_PASSWORD_KEY) }.getOrDefault("")
        } else "" to ""
    }

    private fun testSocks5(server: PublicProxyServer, username: String, password: String): String {
        val parsed = URI(server.url)
        val host = parsed.host ?: error("SOCKS5 host is missing")
        val port = parsed.port.takeIf { it in 1..65535 } ?: error("SOCKS5 port is invalid")
        require(username.isBlank() == password.isBlank()) { "SOCKS5 authentication requires both username and password." }
        Socket().use { raw ->
            raw.connect(InetSocketAddress(host, port), 8000)
            raw.soTimeout = 12000
            val input = java.io.DataInputStream(raw.getInputStream())
            val output = java.io.DataOutputStream(raw.getOutputStream())
            output.write(byteArrayOf(5, 1, if (username.isBlank()) 0 else 2))
            output.flush()
            val version = input.readUnsignedByte()
            val method = input.readUnsignedByte()
            require(version == 5 && method != 0xff) { "SOCKS5 authentication negotiation failed." }
            if (method == 2) {
                require(username.isNotBlank()) { "SOCKS5 server requires a username and password." }
                val userBytes = username.toByteArray(Charsets.UTF_8)
                val passBytes = password.toByteArray(Charsets.UTF_8)
                require(userBytes.size in 1..255 && passBytes.size in 1..255) { "SOCKS5 username and password must be 1–255 UTF-8 bytes." }
                output.writeByte(1); output.writeByte(userBytes.size); output.write(userBytes)
                output.writeByte(passBytes.size); output.write(passBytes); output.flush()
                require(input.readUnsignedByte() == 1 && input.readUnsignedByte() == 0) { "SOCKS5 username/password authentication failed." }
            } else {
                require(method == 0) { "SOCKS5 server selected an unsupported authentication method." }
            }
            val target = "api.ipify.org".toByteArray(Charsets.US_ASCII)
            output.write(byteArrayOf(5, 1, 0, 3, target.size.toByte()))
            output.write(target); output.writeShort(443); output.flush()
            val replyVersion = input.readUnsignedByte()
            val replyCode = input.readUnsignedByte()
            input.readUnsignedByte()
            val addressType = input.readUnsignedByte()
            require(replyVersion == 5 && replyCode == 0) { "SOCKS5 CONNECT request failed (reply=$replyCode)." }
            when (addressType) {
                1 -> skipFully(input, 4)
                3 -> skipFully(input, input.readUnsignedByte())
                4 -> skipFully(input, 16)
                else -> error("SOCKS5 returned an invalid address type.")
            }
            input.readUnsignedShort()
            val sslFactory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
            val ssl = sslFactory.createSocket(raw, "api.ipify.org", 443, true) as javax.net.ssl.SSLSocket
            ssl.soTimeout = 12000
            ssl.use { secure ->
                secure.sslParameters = secure.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                secure.startHandshake()
                secure.outputStream.write(
                    "GET /?format=json HTTP/1.1\r\nHost: api.ipify.org\r\nAccept: application/json\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                )
                secure.outputStream.flush()
                val response = secure.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                return Regex("\\\"ip\\\"\\s*:\\s*\\\"([0-9a-fA-F:.]{3,45})\\\"")
                    .find(response)?.groupValues?.get(1)
                    ?: error("SOCKS5 HTTPS test returned no valid exit IP.")
            }
        }
    }

    private fun skipFully(input: java.io.DataInputStream, byteCount: Int) {
        var remaining = byteCount
        while (remaining > 0) {
            val skipped = input.skipBytes(remaining)
            if (skipped > 0) remaining -= skipped
            else {
                if (input.read() < 0) throw java.io.EOFException("SOCKS5 response ended before the bound address was complete")
                remaining--
            }
        }
    }

    companion object {
        const val ROUTE_APP_PROXY = "app_proxy"
        const val ROUTE_FULL_DEVICE_VPN = "full_device_vpn"
        private const val PROXY_USERNAME_KEY = "proxy_username"
        private const val PROXY_PASSWORD_KEY = "proxy_password"
        private const val KEY_CUSTOM_URLS = "custom_urls"
    }
}

/** Dynamic process-wide selector used by Oreshnik's OpenAI-compatible HTTP client. */
object OreshnikProxyAuthenticator : okhttp3.Authenticator {
    private val credentialCache = ConcurrentHashMap<String, Pair<String, String>>()

    fun cacheCredentials(endpoint: String, credentials: Pair<String, String>) {
        credentialCache[endpoint] = credentials
    }

    fun clearCredentials(endpoint: String) {
        credentialCache.remove(endpoint)
    }

    override fun authenticate(route: okhttp3.Route?, response: okhttp3.Response): okhttp3.Request? {
        val context = OreshnikProxySelector.context() ?: return null
        val prefs = context.getSharedPreferences("public_proxy_settings", Context.MODE_PRIVATE)
        val selected = prefs.getString("selected_url", "").orEmpty()
        val customUrls = prefs.getStringSet("custom_urls", emptySet()).orEmpty()
        val legacyCustom = prefs.getString("custom_url", "").orEmpty()
        if (selected.isBlank() || (selected !in customUrls && selected != legacyCustom)) return null
        val endpoint = runCatching { URI(selected) }.getOrNull() ?: return null
        val address = route?.socketAddress as? InetSocketAddress ?: return null
        if (route.proxy.type() != Proxy.Type.HTTP ||
            !address.hostString.equals(endpoint.host, ignoreCase = true) ||
            address.port != endpoint.port ||
            response.request.header("Proxy-Authorization") != null) return null
        val credentials = credentialCache[selected] ?: run {
            val vault = ApiKeyVault(context)
            val profile = proxyCredentialProfile(selected)
            val scoped = runCatching {
                vault.read("${profile}_username") to vault.read("${profile}_password")
            }.getOrDefault("" to "")
            val value = if (scoped.first.isBlank() && scoped.second.isBlank() && selected == legacyCustom) {
                runCatching { vault.read("proxy_username") to vault.read("proxy_password") }
                    .getOrDefault("" to "")
            } else scoped
            credentialCache[selected] = value
            value
        }
        val (username, password) = credentials
        if (username.isBlank()) return null
        return response.request.newBuilder()
            .header("Proxy-Authorization", Credentials.basic(username, password))
            .build()
    }
}

/** Dynamic process-wide selector used by Oreshnik's OpenAI-compatible HTTP client. */
object OreshnikProxySelector : ProxySelector() {
    @Volatile private var appContext: Context? = null
    fun initialize(context: Context) { appContext = context.applicationContext }
    fun context(): Context? = appContext

    override fun select(uri: URI): List<Proxy> {
        val context = appContext ?: return listOf(Proxy.NO_PROXY)
        val schemeForTarget = uri.scheme?.lowercase()
        val targetHost = uri.host?.lowercase().orEmpty()
        if (schemeForTarget in setOf("http", "https") && isLocalDestination(targetHost)) {
            return listOf(Proxy.NO_PROXY)
        }
        val prefs = context.getSharedPreferences("public_proxy_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return listOf(Proxy.NO_PROXY)
        val raw = prefs.getString("selected_url", "").orEmpty()
        return try {
            val parsed = URI(raw)
            val scheme = parsed.scheme?.lowercase()
            val host = parsed.host?.takeIf { it.isNotBlank() } ?: error("Selected proxy host is missing")
            val port = parsed.port.takeIf { it in 1..65535 } ?: error("Selected proxy port is invalid")
            require(scheme in setOf("http", "https", "socks5")) { "Selected proxy scheme is unsupported" }
            val type = if (scheme == "socks5") Proxy.Type.SOCKS else Proxy.Type.HTTP
            val customUrl = prefs.getString("custom_url", "").orEmpty()
            val isCustom = raw.isNotBlank() &&
                (raw in prefs.getStringSet("custom_urls", emptySet()).orEmpty() || raw == customUrl)
            val authKey = proxyAuthPreferenceKey(raw)
            val authRequired = if (prefs.contains(authKey)) {
                prefs.getBoolean(authKey, false)
            } else if (isCustom && raw == customUrl) {
                // Migrate legacy single-endpoint auth metadata once; never decrypt on every route selection.
                val vault = ApiKeyVault(context)
                val required = runCatching {
                    vault.read("proxy_username").isNotBlank() || vault.read("proxy_password").isNotBlank()
                }.getOrDefault(false)
                prefs.edit().putBoolean(authKey, required).apply()
                required
            } else false
            if (type == Proxy.Type.SOCKS && authRequired) {
                AppFileLogger.warn("Proxy", "Authenticated custom SOCKS5 is unsupported for app-only routing; direct fallback is blocked")
                listOf(failClosedProxy())
            } else listOf(Proxy(type, InetSocketAddress(host, port)))
        } catch (error: Exception) {
            AppFileLogger.warn("Proxy", "Proxy is enabled but its selected endpoint is invalid; direct routing is blocked", error)
            listOf(failClosedProxy())
        }
    }

    private fun isLocalDestination(host: String): Boolean {
        val value = host.removePrefix("[").removeSuffix("]").trimEnd(46.toChar())
        if (value.isBlank() || value == "localhost" || value.endsWith(".localhost") || value.endsWith(".local")) return true
        if (value == "::1" || value == "0.0.0.0" || value.startsWith("::ffff:127.")) return true
        val parts = value.split(46.toChar())
        if (parts.size == 4) {
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val a = octets[0]
            val b = octets[1]
            return a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 100 && b in 64..127)
        }
        return value.startsWith("fc", true) || value.startsWith("fd", true) || value.startsWith("fe80:", true)
    }

    /** One unreachable proxy prevents OkHttp from interpreting an empty list as DIRECT. */
    private fun failClosedProxy(): Proxy =
        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1))

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) {
        AppFileLogger.warn("Proxy", "Selected proxy connection failed; traffic will not fall back to direct routing")
    }
}
