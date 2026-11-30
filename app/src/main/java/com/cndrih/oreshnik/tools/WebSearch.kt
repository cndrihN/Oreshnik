package com.cndrih.oreshnik.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/**
 * Web search for any OpenAI-compatible model, implemented as ordinary function tools.
 * When the composer's "Web search" toggle is on, `web_search` and `web_fetch` are added to the tool list
 * sent with every Chat Completions request and executed on-device. No API key is needed:
 * results come from DuckDuckGo's HTML endpoint, with Wikipedia search as a fallback.
 */
object WebSearch {
    const val SEARCH = "web_search"
    const val FETCH = "web_fetch"
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    private const val MAX_BYTES = 1_500_000L

    /**
     * True for any address the model must never reach: loopback, wildcard, link-local, private (RFC 1918 / IPv6 ULA),
     * carrier-grade NAT, multicast and reserved ranges. Checked on the *resolved* address of every connection,
     * so redirects and DNS tricks cannot slip past a hostname-only check.
     */
    private fun isBlockedAddress(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isMulticastAddress) return true
        val b = a.address
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xff
            val b1 = b[1].toInt() and 0xff
            val b2 = b[2].toInt() and 0xff
            if (b0 == 0) return true                              // 0.0.0.0/8
            if (b0 == 100 && b1 in 64..127) return true           // 100.64.0.0/10 carrier-grade NAT
            if (b0 == 192 && b1 == 0 && b2 == 0) return true      // 192.0.0.0/24
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true  // 198.18.0.0/15 benchmarking
            if (b0 >= 240) return true                            // reserved + broadcast
        } else if (b.size == 16) {
            if ((b[0].toInt() and 0xfe) == 0xfc) return true      // fc00::/7 unique-local
        }
        return false
    }

    /** DNS that refuses to hand out private addresses (covers every hop, including redirects to a hostname). */
    private val publicOnlyDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            if (all.isEmpty() || all.any { isBlockedAddress(it) }) throw UnknownHostException("Blocked: $hostname resolves to a private or local address")
            return all
        }
    }

    /** Network interceptor: re-checks the connected socket's address before any request bytes are sent (covers IP-literal redirects). */
    private val connectionGuard = Interceptor { chain ->
        val remote = chain.connection()?.socket()?.inetAddress
        if (remote != null && isBlockedAddress(remote)) throw IOException("Blocked: connection to a private or local address")
        chain.proceed(chain.request())
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(35, TimeUnit.SECONDS)
        .dns(publicOnlyDns)
        .addNetworkInterceptor(connectionGuard)
        .followRedirects(true).build()

    private val ipv4Literal = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun isWebTool(name: String) = name == SEARCH || name == FETCH

    /** Title/URL pairs from a [SEARCH] result ("1. Title\n   https://..."), used to show site icons next to sources. */
    fun parseResults(output: String): List<Pair<String, String>> =
        Regex("(?m)^\\d+\\.\\s+(.+)\\n\\s+(https?://\\S+)").findAll(output)
            .map { it.groupValues[1].trim() to it.groupValues[2] }.toList()

    fun toolDefinitions(): JSONArray = JSONArray()
        .put(JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", SEARCH)
            .put("description", "Search the web for current information. Returns titles, URLs and snippets. Use it for recent events, facts you are unsure about, or anything that needs up-to-date sources.")
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", JSONObject().put("query", JSONObject().put("type", "string").put("description", "Search query")))
                .put("required", JSONArray().put("query")))))
        .put(JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", FETCH)
            .put("description", "Fetch a web page by URL and return its readable text (truncated). Use after web_search to read a result.")
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", JSONObject().put("url", JSONObject().put("type", "string").put("description", "Absolute https URL")))
                .put("required", JSONArray().put("url")))))

    /** Runs on Dispatchers.IO for the HTML parsing; the network call itself is cancellable (see [get]). */
    suspend fun run(name: String, args: JSONObject): String = withContext(Dispatchers.IO) {
        when (name) {
            SEARCH -> search(args.optString("query").trim())
            FETCH -> fetch(args.optString("url").trim())
            else -> "Unknown web tool: $name"
        }
    }

    /**
     * Cancellable GET. If the calling coroutine is cancelled (the user pressed Stop) the OkHttp call is cancelled
     * immediately instead of running to its timeout. The body is read inside the callback so no blocking read is left
     * on the caller's thread.
     */
    private suspend fun get(url: String): String = suspendCancellableCoroutine { cont ->
        val call = http.newCall(Request.Builder().url(url).header("User-Agent", UA).header("Accept-Language", "en").build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use { r ->
                        if (!r.isSuccessful) error("HTTP ${r.code}")
                        val source = r.body?.source() ?: return@use ""
                        source.request(MAX_BYTES)
                        String(source.buffer.readByteArray(minOf(source.buffer.size, MAX_BYTES)), Charsets.UTF_8)
                    }
                }
                if (cont.isActive) cont.resumeWith(result)
            }
        })
    }

    /** Like runCatching, but never swallows cancellation, so Stop is honoured between fallbacks. */
    private suspend fun <T> attempt(block: suspend () -> T): T? =
        try { block() } catch (cancelled: CancellationException) { throw cancelled } catch (ignored: Exception) { null }

    private fun clean(html: String): String =
        android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString().replace(Regex("\\s+"), " ").trim()

    private suspend fun search(query: String): String {
        if (query.isBlank()) return "Tool error: empty query"
        val ddg = attempt { duckDuckGo(query) }.orEmpty()
        if (ddg.isNotBlank()) return ddg
        val wiki = attempt { wikipedia(query) }.orEmpty()
        return wiki.ifBlank { "No results found for \"$query\". Try different keywords." }
    }

    private suspend fun duckDuckGo(query: String): String {
        val html = get("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(query, "UTF-8"))
        val links = Regex("<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).toList()
        val snippets = Regex("<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).map { clean(it.groupValues[1]) }.toList()
        val out = StringBuilder()
        links.take(6).forEachIndexed { i, m ->
            var href = m.groupValues[1].replace("&amp;", "&")
            Regex("uddg=([^&]+)").find(href)?.let { href = URLDecoder.decode(it.groupValues[1], "UTF-8") }
            if (href.startsWith("//")) href = "https:$href"
            out.append("${i + 1}. ${clean(m.groupValues[2])}\n   $href\n")
            snippets.getOrNull(i)?.takeIf { it.isNotBlank() }?.let { out.append("   $it\n") }
        }
        return out.toString().trim()
    }

    private suspend fun wikipedia(query: String): String {
        val json = JSONObject(get("https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=5&srsearch=" + URLEncoder.encode(query, "UTF-8")))
        val items = json.optJSONObject("query")?.optJSONArray("search") ?: return ""
        val out = StringBuilder("(Fallback source: Wikipedia)\n")
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val title = item.optString("title")
            out.append("${i + 1}. $title\n   https://en.wikipedia.org/wiki/${URLEncoder.encode(title.replace(' ', '_'), "UTF-8")}\n   ${clean(item.optString("snippet"))}\n")
        }
        return out.toString().trim()
    }

    private suspend fun fetch(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return "Tool error: invalid URL"
        if (parsed.scheme != "https" && parsed.scheme != "http") return "Tool error: only http(s) URLs are allowed"
        // Fast, friendly rejection of IP-literal URLs. Hostnames, redirects and DNS rebinding are enforced by
        // publicOnlyDns + connectionGuard on the actual connection, so a redirect to a private address is blocked too.
        val host = parsed.host
        if (ipv4Literal.matches(host) || host.contains(':')) {
            val literal = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (literal == null || isBlockedAddress(literal)) return "Tool error: this address is not allowed"
        }
        val html = try {
            get(parsed.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            return if (e.message.orEmpty().startsWith("Blocked")) "Tool error: this address is not allowed" else "Tool error: ${e.message}"
        }
        val stripped = html.replace(Regex("(?is)<(script|style|noscript|svg|nav|footer|header)[^>]*>.*?</\\1>"), " ")
        val text = clean(stripped)
        return if (text.length > 12_000) text.take(12_000) + "\n[truncated]" else text.ifBlank { "The page has no readable text." }
    }
}
