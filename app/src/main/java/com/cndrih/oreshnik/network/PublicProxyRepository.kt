package com.cndrih.oreshnik.network

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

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
    private val prefs = context.applicationContext.getSharedPreferences("public_proxy_settings", Context.MODE_PRIVATE)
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
    fun isEnabled(): Boolean = prefs.getBoolean("enabled", false)
    fun setEnabled(enabled: Boolean) { prefs.edit().putBoolean("enabled", enabled).apply() }
    fun select(url: String) { prefs.edit().putString("selected_url", url).apply() }

    fun refresh(): List<PublicProxyServer> {
        val collected = linkedMapOf<String, PublicProxyServer>()
        listOf("http", "socks5").forEach { protocol ->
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
        }
        val result = collected.values.sortedWith(compareBy<PublicProxyServer> { if (it.latencyMs < 0) Int.MAX_VALUE else it.latencyMs })
            .take(150)
        val json = JSONArray()
        result.forEach { p ->
            json.put(JSONObject().put("url", p.url).put("protocol", p.protocol).put("country", p.country)
                .put("latencyMs", p.latencyMs).put("anonymity", p.anonymity).put("checkedAt", p.checkedAt)
                .put("status", p.status).put("exitIp", p.exitIp))
        }
        prefs.edit().putString("servers_json", json.toString()).putLong("last_refresh", System.currentTimeMillis()).apply()
        AppFileLogger.info("Proxy", "Refreshed public proxy directory: ${result.size} candidates")
        return result
    }

    /** A server is considered usable only after an HTTPS request succeeds through it on this device. */
    fun test(server: PublicProxyServer): PublicProxyServer {
        val parsed = URI(server.url)
        val type = if (parsed.scheme.equals("socks5", true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
        val proxy = Proxy(type, InetSocketAddress(parsed.host, parsed.port))
        val client = OkHttpClient.Builder().proxy(proxy)
            .connectTimeout(7, TimeUnit.SECONDS).readTimeout(7, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS).build()
        val started = System.nanoTime()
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
}

/** Dynamic process-wide selector used by Oreshnik's OpenAI-compatible HTTP client. */
object OreshnikProxySelector : ProxySelector() {
    @Volatile private var appContext: Context? = null
    fun initialize(context: Context) { appContext = context.applicationContext }

    override fun select(uri: URI): List<Proxy> {
        val context = appContext ?: return listOf(Proxy.NO_PROXY)
        val prefs = context.getSharedPreferences("public_proxy_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return listOf(Proxy.NO_PROXY)
        val raw = prefs.getString("selected_url", "").orEmpty()
        return runCatching {
            val parsed = URI(raw)
            val host = parsed.host ?: error("Selected proxy host is missing")
            val port = parsed.port.takeIf { it in 1..65535 } ?: error("Selected proxy port is invalid")
            val type = if (parsed.scheme.equals("socks5", true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
            listOf(Proxy(type, InetSocketAddress(host, port)))
        }.getOrElse {
            AppFileLogger.warn("Proxy", "Proxy enabled but no valid selected endpoint is configured")
            emptyList()
        }
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) {
        AppFileLogger.warn("Proxy", "Selected proxy connection failed; traffic will not fall back to direct routing")
    }
}
