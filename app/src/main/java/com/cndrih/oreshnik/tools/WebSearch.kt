package com.cndrih.oreshnik.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
import com.cndrih.oreshnik.data.RichResult
import com.cndrih.oreshnik.AppFileLogger
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import java.io.IOException
import java.net.InetAddress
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
    const val IMAGE_SEARCH = "web_image_search"
    const val VIDEO_SEARCH = "web_video_search"
    const val FILE_SEARCH = "web_file_search"
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    private const val MAX_BYTES = 1_500_000L
    private const val MAX_IMAGE_DOWNLOAD_BYTES = 8L * 1024L * 1024L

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
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** Candidate image downloads never follow redirects; DNS and connected-socket guards are inherited. */
    private val imageFetchHttp = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val ipv4Literal = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun isWebTool(name: String) = name in setOf(SEARCH, FETCH, IMAGE_SEARCH, VIDEO_SEARCH, FILE_SEARCH)

    /** Title/URL pairs from a [SEARCH] result ("1. Title\n   https://..."), used to show site icons next to sources. */
    fun parseResults(output: String): List<Pair<String, String>> =
        Regex("(?m)^\\d+\\.\\s+(.+)\\n\\s+(https?://\\S+)").findAll(output)
            .map { it.groupValues[1].trim() to it.groupValues[2] }.toList()

    /**
     * Advanced image verification is not the general Web search setting.
     * It exposes image search only; source pages can be opened through browser_use.
     * Generic web_search/web_fetch are advertised only when the separate Web search
     * setting is enabled.
     */
    fun imageVerificationToolDefinitions(): JSONArray {
        val all = toolDefinitions()
        val selected = JSONArray()
        for (index in 0 until all.length()) {
            val definition = all.optJSONObject(index) ?: continue
            val name = definition.optJSONObject("function")?.optString("name").orEmpty()
            if (name == IMAGE_SEARCH) selected.put(definition)
        }
        return selected
    }

    fun toolDefinitions(): JSONArray {
        val searchProperties = JSONObject()
            .put("query", JSONObject().put("type", "string")
                .put("description", "The main subject, question or entity to search for. You may include Google dork operators directly in this query, for example site:example.gov filetype:pdf inurl:reports after:2026-01-01. Keep operator expressions intact; do not quote the entire dork."))
            .put("mode", JSONObject().put("type", "string")
                .put("enum", JSONArray(listOf("quick", "advanced", "deep")))
                .put("description", "quick searches one query. advanced and deep expand natural-language queries, but preserve a query that already contains Google dork operators as-is so site:, filetype:, inurl:, intitle:, after: and before: retain their meaning. Wikipedia fallback is skipped for constrained/operator searches."))
            .put("engines", JSONObject().put("type", "array")
                .put("items", JSONObject().put("type", "string").put("enum", JSONArray(listOf("google", "bing", "duckduckgo"))))
                .put("description", "Optional engines to use. Defaults to Google, Bing and DuckDuckGo in parallel."))
            .put("site", JSONObject().put("type", "string").put("description", "Optional domain restriction, for example example.com."))
            .put("file_type", JSONObject().put("type", "string").put("description", "Optional extension such as pdf, docx, xlsx, mp3 or apk."))
            .put("exact_phrase", JSONObject().put("type", "string").put("description", "Optional additional exact phrase. Do not put an entire Google dork expression here; put operators in query or operators so they are not quoted as literal words."))
            .put("exclude_terms", JSONObject().put("type", "array")
                .put("items", JSONObject().put("type", "string"))
                .put("description", "Optional terms to exclude from results."))
            .put("after", JSONObject().put("type", "string").put("description", "Optional publication/content date lower bound, YYYY-MM-DD."))
            .put("before", JSONObject().put("type", "string").put("description", "Optional publication/content date upper bound, YYYY-MM-DD."))
            .put("operators", JSONObject().put("type", "string")
                .put("description", "Optional public Google-style operator clauses: site:, filetype:/ext:, intitle:, allintitle:, inurl:, allinurl:, intext:, inanchor:, after:, before:, related:. Example: site:github.com inurl:issues intitle:Android. Operators may also be supplied inline in query."))
            .put("max_results", JSONObject().put("type", "integer").put("minimum", 3).put("maximum", 15)
                .put("description", "Maximum combined results, 3–15; defaults to 12."))
        return JSONArray()
            .put(JSONObject().put("type", "function").put("function", JSONObject()
                .put("name", SEARCH)
                .put("description", "Multi-engine web research across Google, Bing and DuckDuckGo. Search engines run concurrently and results are deduplicated. Google dork operators can be provided inline in query or in operators. Do not wrap a complete operator expression in exact_phrase. Advanced/deep modes preserve inline dork syntax instead of quoting or broadening it; Wikipedia fallback is used only for unconstrained natural-language queries. When no results are returned for an operator query, inspect the supplied search URL with browser_use instead of repeating the same request or switching to unrelated local commands. For broad or difficult research, split natural-language topics into 2–4 focused searches, then verify important claims by calling web_fetch on primary sources. Keep searches to public, authorized information; do not use operators to hunt credentials, authentication tokens, private personal data or restricted files, or to bypass access controls.")
                .put("parameters", JSONObject().put("type", "object")
                    .put("properties", searchProperties)
                    .put("required", JSONArray().put("query")))))
            .put(JSONObject().put("type", "function").put("function", JSONObject()
                .put("name", FETCH)
                .put("description", "Fetch a public web page by URL and return its readable text (truncated). Use after web_search to verify important results, prioritizing original documents and primary sources.")
                .put("parameters", JSONObject().put("type", "object")
                    .put("properties", JSONObject().put("url", JSONObject().put("type", "string").put("description", "Absolute HTTP or HTTPS URL")))
                    .put("required", JSONArray().put("url")))))
            .put(JSONObject().put("type", "function").put("function", JSONObject()
                .put("name", IMAGE_SEARCH)
                .put("description", "Search for images and return visual image results with thumbnails, descriptions and source-page links. Use this for requests to find, show or search for pictures, photographs, drawings, logos or visual examples.")
                .put("parameters", JSONObject().put("type", "object")
                    .put("properties", JSONObject().put("query", JSONObject().put("type", "string").put("description", "What the user wants to see in image results")))
                    .put("required", JSONArray().put("query")))))
            .put(JSONObject().put("type", "function").put("function", JSONObject()
                .put("name", VIDEO_SEARCH)
                .put("description", "Search for videos and return watch-page links with thumbnail previews, titles and descriptions. Use this for requests to find or show videos.")
                .put("parameters", JSONObject().put("type", "object")
                    .put("properties", JSONObject().put("query", JSONObject().put("type", "string").put("description", "What the user wants to watch")))
                    .put("required", JSONArray().put("query")))))
            .put(JSONObject().put("type", "function").put("function", JSONObject()
                .put("name", FILE_SEARCH)
                .put("description", "Search for public files such as PDF, MP3, APK, documents, spreadsheets and archives. Returns typed file cards when a direct file link is available.")
                .put("parameters", JSONObject().put("type", "object")
                    .put("properties", JSONObject()
                        .put("query", JSONObject().put("type", "string").put("description", "Describe the public file or its subject"))
                        .put("file_type", JSONObject().put("type", "string").put("enum", JSONArray(listOf("any", "pdf", "mp3", "apk", "docx", "xlsx", "pptx", "zip")))
                            .put("description", "Optional preferred file extension.")))
                    .put("required", JSONArray().put("query")))))
    }

    data class WebToolResponse(val output: String, val richResults: List<RichResult> = emptyList())

    /** Compatibility wrapper for callers that only need text. */
    suspend fun run(name: String, args: JSONObject): String = runWithResults(name, args).output

    /** Text goes to the model; structured items are shown separately in the user's assistant reply card. */
    suspend fun runWithResults(
        name: String,
        args: JSONObject,
        onProgress: ((ToolProgressUpdate) -> Unit)? = null
    ): WebToolResponse = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        val query = args.optString("query").trim()
        val host = if (name == FETCH) hostOf(args.optString("url").trim()) else ""
        val toolName = name.take(48)
        val progressTitle = when (name) {
            IMAGE_SEARCH -> "Searching images"
            VIDEO_SEARCH -> "Searching videos"
            FILE_SEARCH -> "Searching files"
            FETCH -> "Reading web page"
            else -> "Searching the web"
        }
        onProgress?.invoke(
            ToolProgressUpdate(progressTitle, "Preparing search request…", newOperation = true)
        )
        val requestedEngineCount = args.optJSONArray("engines")?.length() ?: 0
        val effectiveEngineCount = if (name == SEARCH && requestedEngineCount == 0) 3 else requestedEngineCount.coerceAtMost(3)
        AppFileLogger.functionEvent(
            "WebSearch", "runWithResults", "START",
            "tool=" + toolName + " queryChars=" + query.length +
                " mode=" + args.optString("mode", "default").take(16) +
                " engineCount=" + effectiveEngineCount +
                " host=" + host
        )
        try {
            val result = when (name) {
                SEARCH -> advancedSearch(args, onProgress)
                FETCH -> WebToolResponse(fetch(args.optString("url").trim()))
                IMAGE_SEARCH -> imageSearch(query)
                VIDEO_SEARCH -> videoSearch(query)
                FILE_SEARCH -> fileSearch(query, args.optString("file_type", "any"))
                else -> WebToolResponse("Unknown web tool: $name")
            }
            val failed = result.output.startsWith("Tool error:") ||
                result.output.contains(" search failed:", true) ||
                (name == IMAGE_SEARCH && result.richResults.isEmpty()) ||
                (name == SEARCH && (
                    result.output.startsWith("No external web results were returned", true) ||
                        result.output.startsWith("No usable external results were parsed", true) ||
                        result.output.startsWith("No usable web results were parsed", true) ||
                        result.output.startsWith("No results found", true)
                    ))
            if (failed) {
                onProgress?.invoke(ToolProgressUpdate(progressTitle, "Search could not complete; check the reported error."))
            } else {
                onProgress?.invoke(
                    ToolProgressUpdate(
                        progressTitle, "Search operation completed.",
                        completedUnits = 100L, totalUnits = 100L
                    )
                )
            }
            AppFileLogger.functionEvent(
                "WebSearch", "runWithResults",
                if (failed) "COMPLETED_WITH_WARNING" else "SUCCESS",
                "tool=" + toolName + " richResults=" + result.richResults.size +
                    " outputChars=" + result.output.length +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            result
        } catch (cancelled: CancellationException) {
            AppFileLogger.functionEvent(
                "WebSearch", "runWithResults", "CANCELLED",
                "tool=" + toolName + " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.warn(
                "WebSearch",
                "Web tool failed tool=" + toolName + " host=" + host +
                    " type=" + error.javaClass.simpleName
            )
            AppFileLogger.functionEvent(
                "WebSearch", "runWithResults", "FAILED",
                "tool=" + toolName + " errorType=" + error.javaClass.simpleName +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            throw error
        }
    }

    /**
     * Cancellable GET. If the calling coroutine is cancelled (the user pressed Stop) the OkHttp call is cancelled
     * immediately instead of running to its timeout. The body is read inside the callback so no blocking read is left
     * on the caller's thread.
     */
    /**
     * Validates literals before opening a socket and follows redirects manually so OkHttp
     * cannot connect to a private IP literal before the interceptor gets a chance to reject it.
     */
    internal fun validatePublicWebTarget(url: okhttp3.HttpUrl) {
        if (url.scheme != "https" && url.scheme != "http") {
            throw IOException("Blocked: only HTTP(S) destinations are allowed")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IOException("Blocked: URL user-info is not allowed")
        }
        val host = url.host
        if (ipv4Literal.matches(host) || host.contains(':')) {
            val literal = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (literal == null || isBlockedAddress(literal)) {
                throw IOException("Blocked: this IP address is private, local or reserved")
            }
        }
    }

    private suspend fun executeWithoutRedirects(url: okhttp3.HttpUrl): Response =
        suspendCancellableCoroutine { cont ->
            val request = Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Accept-Language", "en")
                .build()
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (cont.isActive) cont.resumeWithException(error)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resumeWith(Result.success(response))
                    else response.close()
                }
            })
        }

    private suspend fun get(url: String): String {
        var current = url.toHttpUrlOrNull() ?: throw IOException("Invalid URL")
        var redirects = 0
        while (true) {
            validatePublicWebTarget(current)
            val outcome = executeWithoutRedirects(current).use { response ->
                if (response.code in setOf(300, 301, 302, 303, 307, 308)) {
                    if (redirects >= 5) throw IOException("Too many redirects")
                    redirects++
                    val location = response.header("Location")
                        ?: throw IOException("HTTP ${response.code} redirect omitted Location")
                    val target = response.request.url.resolve(location)
                        ?: throw IOException("Invalid redirect destination")
                    validatePublicWebTarget(target)
                    target to null
                } else {
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: return@use null to ""
                    val mediaType = body.contentType()
                    val contentType = mediaType?.toString().orEmpty()
                    if (!WebSearchHtmlParser.isTextualContentType(contentType)) {
                        throw IOException("The requested URL returned non-text content ($contentType). Use web_file_search or the browser download action for binary files.")
                    }
                    val source = body.source()
                    source.request(MAX_BYTES)
                    val bytes = source.buffer.readByteArray(minOf(source.buffer.size, MAX_BYTES))
                    if (WebSearchHtmlParser.isLikelyBinaryPayload(bytes)) {
                        throw IOException("The requested URL returned binary file data. Use web_file_search or the browser download action instead.")
                    }
                    val charset = mediaType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                    null to String(bytes, charset)
                }
            }
            val redirect = outcome.first
            if (redirect != null) current = redirect else return outcome.second.orEmpty()
        }
    }

    /**
     * Fetch a public HTTPS image-search candidate for on-device comparison. Redirects are disabled,
     * public-address DNS/socket guards remain active, and the response is capped at 8 MiB.
     * The caller's attached image is never sent to this endpoint.
     */
    suspend fun downloadPublicImage(url: String): ByteArray {
        val startedAt = SystemClock.elapsedRealtime()
        val host = hostOf(url)
        AppFileLogger.functionEvent(
            "ImageVerification", "downloadCandidate", "START",
            "host=" + host + " urlChars=" + url.length + " maxBytes=" + MAX_IMAGE_DOWNLOAD_BYTES
        )
        try {
            val parsed = url.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("The candidate image URL is invalid.")
            require(parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty()) {
                "Only public HTTPS image URLs without embedded credentials are supported."
            }
            val request = Request.Builder()
                .url(parsed)
                .header("User-Agent", UA)
                .header("Accept", "image/avif,image/webp,image/apng,image/jpeg,image/png,image/gif,*/*;q=0.5")
                .build()
            val bytes = suspendCancellableCoroutine<ByteArray> { cont ->
                val call = imageFetchHttp.newCall(request)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        if (cont.isActive) cont.resumeWithException(error)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use { r ->
                                require(r.code !in 300..399) {
                                    "The candidate image redirected. Open the source page and use its final HTTPS image URL."
                                }
                                if (!r.isSuccessful) error("Candidate image request failed with HTTP " + r.code + ".")
                                val body = r.body ?: error("The candidate image response was empty.")
                                val type = body.contentType()
                                require(type?.type == "image" && type.subtype != "svg+xml") {
                                    "The candidate URL did not return a supported raster image."
                                }
                                val expectedLength = body.contentLength()
                                require(expectedLength == -1L || expectedLength <= MAX_IMAGE_DOWNLOAD_BYTES) {
                                    "The candidate image exceeds the 8 MiB comparison limit."
                                }
                                val output = java.io.ByteArrayOutputStream()
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(16 * 1024)
                                    var total = 0
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        total += count
                                        require(total <= MAX_IMAGE_DOWNLOAD_BYTES) {
                                            "The candidate image exceeded the 8 MiB comparison limit."
                                        }
                                        output.write(buffer, 0, count)
                                    }
                                }
                                output.toByteArray().also {
                                    require(it.isNotEmpty()) { "The candidate image was empty." }
                                }
                            }
                        }
                        if (cont.isActive) cont.resumeWith(result)
                    }
                })
            }
            AppFileLogger.functionEvent(
                "ImageVerification", "downloadCandidate", "SUCCESS",
                "host=" + host + " bytes=" + bytes.size +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            return bytes
        } catch (cancelled: CancellationException) {
            AppFileLogger.functionEvent(
                "ImageVerification", "downloadCandidate", "CANCELLED",
                "host=" + host + " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.warn(
                "ImageVerification",
                "Candidate image download rejected or failed host=" + host +
                    " type=" + error.javaClass.simpleName
            )
            AppFileLogger.functionEvent(
                "ImageVerification", "downloadCandidate",
                if (error is IllegalArgumentException) "REJECTED" else "FAILED",
                "host=" + host + " errorType=" + error.javaClass.simpleName +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            throw error
        }
    }

    /** Like runCatching, but never swallows cancellation, so Stop is honoured between fallbacks. */
    private suspend fun <T> attempt(block: suspend () -> T): T? =
        try { block() } catch (cancelled: CancellationException) { throw cancelled } catch (ignored: Exception) { null }

    private fun clean(html: String): String =
        WebSearchHtmlParser.cleanHtmlToText(html, maxChars = 12_000)

    private data class SearchHit(
        val title: String,
        val url: String,
        val snippet: String,
        val engine: String
    )

    private data class SearchEngineOutcome(
        val hits: List<SearchHit>,
        val blockedReason: String? = null,
        val errorType: String? = null
    )

    private data class SearchCollection(
        val hits: List<SearchHit>,
        val blockedEngines: List<String> = emptyList(),
        val failedEngines: List<String> = emptyList()
    )

    private class SearchProviderChallengeException(
        val reason: String
    ) : IOException(reason)

    private fun requireUnchallengedSearchPage(html: String, engine: String) {
        val reason = WebSearchHtmlParser.detectSearchChallengeReason(html, engine)
        if (reason != null) throw SearchProviderChallengeException(reason)
    }


    private fun jsonStringArray(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            array.optString(index).trim().takeIf { it.isNotBlank() }
        }
    }

    private suspend fun advancedSearch(
        args: JSONObject,
        onProgress: ((ToolProgressUpdate) -> Unit)? = null
    ): WebToolResponse {
        val query = args.optString("query").trim().take(800)
        if (query.isBlank()) return WebToolResponse("Tool error: empty query")

        val mode = args.optString("mode", "advanced").lowercase()
            .takeIf { it in setOf("quick", "advanced", "deep") } ?: "advanced"
        val enginesFromArgs = jsonStringArray(args.optJSONArray("engines"))
            .map { it.lowercase() }.filter { it in WebSearchQueryBuilder.supportedEngines }.distinct()
        val engines = enginesFromArgs.ifEmpty { listOf("google", "bing", "duckduckgo") }.take(3)
        val variants = WebSearchQueryBuilder.buildVariants(
            query = query,
            mode = mode,
            site = args.optString("site"),
            fileType = args.optString("file_type"),
            exactPhrase = args.optString("exact_phrase"),
            excludeTerms = jsonStringArray(args.optJSONArray("exclude_terms")),
            after = args.optString("after"),
            before = args.optString("before"),
            operators = args.optString("operators")
        )
        if (variants.isEmpty()) return WebToolResponse("Tool error: the search query contains no searchable text.")

        val allowWikipediaFallback = WebSearchQueryBuilder.allowsWikipediaFallback(
            query = query,
            site = args.optString("site"),
            fileType = args.optString("file_type"),
            exactPhrase = args.optString("exact_phrase"),
            excludeTerms = jsonStringArray(args.optJSONArray("exclude_terms")),
            after = args.optString("after"),
            before = args.optString("before"),
            operators = args.optString("operators")
        )
        val limit = args.optInt("max_results", 12).coerceIn(3, 15)
        val searchCollection = collectSearchHits(
            variants, engines, limit, onProgress = onProgress, progressTitle = "Searching the web"
        )
        val hits = searchCollection.hits
        val searchUrl = WebSearchQueryBuilder.searchUrl(engines.first(), variants.first())
        val output = if (hits.isEmpty()) {
            val fallback = if (allowWikipediaFallback) {
                AppFileLogger.functionEvent("WebSearch", "advancedFallback", "START", "source=wikipedia")
                onProgress?.invoke(
                    ToolProgressUpdate("Searching the web", "Trying the Wikipedia fallback search…", newOperation = true)
                )
                attempt { wikipedia(query) }.orEmpty().also { result ->
                    AppFileLogger.functionEvent(
                        "WebSearch", "advancedFallback", if (result.isBlank()) "EMPTY" else "SUCCESS",
                        "source=wikipedia resultCount=" + parseDetailedResults(result).size +
                            " outputChars=" + result.length
                    )
                }
            } else {
                // Do not feed Google dorks, date/site filters or exact-phrase constraints to
                // Wikipedia's natural-language API: it cannot honour those operators and its
                // empty response is not evidence that the original web query was invalid.
                AppFileLogger.functionEvent(
                    "WebSearch", "advancedFallback", "SKIPPED",
                    "reason=google_dork_or_structured_filter"
                )
                ""
            }
            fallback.ifBlank {
                val providerStatus = when {
                    searchCollection.blockedEngines.isNotEmpty() ->
                        "Search-provider verification/block pages were detected for " +
                            searchCollection.blockedEngines.joinToString(", ") + ". This is not proof that the query has no indexed results."
                    searchCollection.failedEngines.isNotEmpty() ->
                        "Search requests failed for " + searchCollection.failedEngines.joinToString(", ") +
                            ". Check network access, provider reachability and response status."
                    else ->
                        "The providers returned pages from which no usable result links could be parsed. This can indicate changed page markup, a consent page or an empty result set."
                }
                if (!allowWikipediaFallback) {
                    "No usable external results were parsed for \"$query\" across " + engines.joinToString(", ") +
                        ". " + providerStatus + " Wikipedia fallback was skipped because it cannot honour Google-style operators or structured filters. " +
                        "Open the generated search URL with browser_use, inspect the visible page and complete any human verification manually.\n" +
                        "Search URL: " + searchUrl
                } else {
                    "No usable external results were parsed for \"$query\" across " + engines.joinToString(", ") +
                        ". " + providerStatus + " Try opening a provider search page with browser_use to inspect the response."
                }
            }
        } else {
            buildString {
                appendLine("Multi-engine search for \"$query\" · mode=$mode · engines=${engines.joinToString(", ")}")
                if (variants.size > 1) appendLine("Query variants: ${variants.size}")
                hits.forEachIndexed { index, hit ->
                    appendLine("${index + 1}. ${hit.title} [${hit.engine}]")
                    appendLine("   ${hit.url}")
                    if (hit.snippet.isNotBlank()) appendLine("   ${hit.snippet}")
                }
            }.trim()
        }
        val rich = extractDirectFileResults(output).map { it.copy(searchUrl = searchUrl) }
        AppFileLogger.info(
            "WebSearch",
            "Completed mode=$mode engines=${engines.joinToString(",")} variants=${variants.size} " +
                "results=${hits.size} blockedEngines=${searchCollection.blockedEngines.size} " +
                "failedEngines=${searchCollection.failedEngines.size} queryChars=${query.length}"
        )
        return WebToolResponse(output, rich)
    }

    private suspend fun search(query: String): String {
        if (query.isBlank()) return "Tool error: empty query"
        val collection = collectSearchHits(
            queries = listOf(query.take(800)),
            engines = listOf("google", "bing", "duckduckgo"),
            limit = 12
        )
        val hits = collection.hits
        if (hits.isEmpty()) {
            val allowWikipediaFallback = WebSearchQueryBuilder.allowsWikipediaFallback(query)
            val wiki = if (allowWikipediaFallback) attempt { wikipedia(query) }.orEmpty() else ""
            return wiki.ifBlank {
                when {
                    collection.blockedEngines.isNotEmpty() ->
                        "Search-provider verification/throttling was detected for " +
                            collection.blockedEngines.joinToString(", ") +
                            ". This is not proof that the query has no results. Open the provider search page with browser_use and complete any verification manually."
                    collection.failedEngines.isNotEmpty() ->
                        "Search requests failed for " + collection.failedEngines.joinToString(", ") +
                            ". Check provider reachability, HTTP status and network access."
                    !allowWikipediaFallback ->
                        "No usable web results were parsed for \"$query\". Google-style operators cannot be honoured by Wikipedia, so its fallback was skipped."
                    else ->
                        "No usable web results were parsed for \"$query\". Search pages may have changed markup, returned a consent page or contained no matches."
                }
            }
        }
        return buildString {
            hits.forEachIndexed { index, hit ->
                appendLine("${index + 1}. ${hit.title} [${hit.engine}]")
                appendLine("   ${hit.url}")
                if (hit.snippet.isNotBlank()) appendLine("   ${hit.snippet}")
            }
        }.trim()
    }

    private suspend fun collectSearchHits(
        queries: List<String>,
        engines: List<String>,
        limit: Int,
        onProgress: ((ToolProgressUpdate) -> Unit)? = null,
        progressTitle: String = "Searching the web"
    ): SearchCollection = coroutineScope {
        val queryList = queries.take(3)
        val engineList = engines.take(3)
        if (queryList.isEmpty() || engineList.isEmpty()) return@coroutineScope SearchCollection(emptyList())

        // Keep every engine represented in the merged results instead of letting the first
        // provider consume the entire result limit before the other providers are considered.
        val totalAttempts = queryList.size * engineList.size
        val completedAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        onProgress?.invoke(
            ToolProgressUpdate(
                progressTitle,
                "Searching " + engineList.joinToString(", ") + " across " + queryList.size + " query variation(s)…",
                completedUnits = 0L,
                totalUnits = totalAttempts.toLong()
            )
        )
        val tasks = queryList.flatMap { query ->
            engineList.map { engine ->
                async(Dispatchers.IO) {
                    val outcome = searchWithDiagnostics(query, engine)
                    val completed = completedAttempts.incrementAndGet()
                    val state = when {
                        outcome.blockedReason != null -> "verification required"
                        outcome.errorType != null -> "request failed"
                        outcome.hits.isEmpty() -> "no links parsed"
                        else -> "results found"
                    }
                    onProgress?.invoke(
                        ToolProgressUpdate(
                            progressTitle,
                            engine.replaceFirstChar { it.uppercase() } + " finished · " + state +
                                " · " + completed + " of " + totalAttempts + " search attempts",
                            completedUnits = completed.toLong(),
                            totalUnits = totalAttempts.toLong()
                        )
                    )
                    outcome
                }
            }
        }
        val taskResults = tasks.awaitAll()
        val perEngine = engineList.indices.map { engineIndex ->
            queryList.indices.flatMap { queryIndex ->
                taskResults.getOrNull(queryIndex * engineList.size + engineIndex)?.hits.orEmpty()
            }
        }
        val blockedEngines = engineList.filter { engine ->
            taskResults.withIndex().any { (index, outcome) ->
                engineList[index % engineList.size] == engine && outcome.blockedReason != null
            }
        }.distinct()
        val failedEngines = engineList.filter { engine ->
            taskResults.withIndex().any { (index, outcome) ->
                engineList[index % engineList.size] == engine && outcome.errorType != null
            }
        }.distinct()
        val interleaved = mutableListOf<SearchHit>()
        val seenUrls = mutableSetOf<String>()
        var offset = 0
        while (interleaved.size < limit) {
            var added = false
            perEngine.forEach { results ->
                results.getOrNull(offset)?.let { hit ->
                    val key = hit.url.substringBefore('#').trimEnd('/').lowercase()
                    if (RichResult.isHttpUrl(hit.url) && hit.title.isNotBlank() && seenUrls.add(key)) {
                        interleaved += hit
                        added = true
                    }
                }
            }
            if (!added && perEngine.all { it.size <= offset }) break
            offset++
        }
        SearchCollection(interleaved.take(limit), blockedEngines, failedEngines)
    }

    private suspend fun searchWithDiagnostics(query: String, engine: String): SearchEngineOutcome {
        val startedAt = SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent(
            "WebSearch", "searchEngine", "START",
            "engine=" + engine + " queryChars=" + query.length
        )
        return try {
            val hits = searchWithEngine(query, engine)
            AppFileLogger.functionEvent(
                "WebSearch", "searchEngine", if (hits.isEmpty()) "EMPTY" else "SUCCESS",
                "engine=" + engine + " results=" + hits.size +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            SearchEngineOutcome(hits)
        } catch (cancelled: CancellationException) {
            AppFileLogger.functionEvent(
                "WebSearch", "searchEngine", "CANCELLED",
                "engine=" + engine + " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            throw cancelled
        } catch (blocked: SearchProviderChallengeException) {
            AppFileLogger.warn("WebSearch", "Search engine " + engine + " requires verification: " + blocked.reason)
            AppFileLogger.functionEvent(
                "WebSearch", "searchEngine", "BLOCKED",
                "engine=" + engine + " reason=" + blocked.reason +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            SearchEngineOutcome(emptyList(), blockedReason = blocked.reason)
        } catch (error: IOException) {
            val status = Regex("""HTTP\s+(403|429)""")
                .find(error.message.orEmpty())?.groupValues?.getOrNull(1)
            if (status != null) {
                val reason = "HTTP $status from search provider (access denied or throttled)"
                AppFileLogger.warn("WebSearch", "Search engine " + engine + " blocked: " + reason)
                AppFileLogger.functionEvent(
                    "WebSearch", "searchEngine", "BLOCKED",
                    "engine=" + engine + " reason=" + reason +
                        " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
                )
                SearchEngineOutcome(emptyList(), blockedReason = reason)
            } else {
                AppFileLogger.warn(
                    "WebSearch",
                    "Search engine " + engine + " failed · type=" + error.javaClass.simpleName
                )
                AppFileLogger.functionEvent(
                    "WebSearch", "searchEngine", "FAILED",
                    "engine=" + engine + " errorType=" + error.javaClass.simpleName +
                        " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
                )
                SearchEngineOutcome(emptyList(), errorType = error.javaClass.simpleName)
            }
        } catch (error: Exception) {
            AppFileLogger.warn(
                "WebSearch",
                "Search engine " + engine + " failed · type=" + error.javaClass.simpleName
            )
            AppFileLogger.functionEvent(
                "WebSearch", "searchEngine", "FAILED",
                "engine=" + engine + " errorType=" + error.javaClass.simpleName +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            SearchEngineOutcome(emptyList(), errorType = error.javaClass.simpleName)
        }
    }

    private suspend fun searchWithEngine(query: String, engine: String): List<SearchHit> =
        when (engine) {
            "google" -> googleSearch(query)
            "bing" -> bingSearch(query)
            else -> duckDuckGoSearch(query)
        }

    private suspend fun googleSearch(query: String): List<SearchHit> {
        val html = get(WebSearchQueryBuilder.searchUrl("google", query) + "&num=10")
        requireUnchallengedSearchPage(html, "Google")
        return WebSearchHtmlParser.parseGoogleResults(html).map {
            SearchHit(it.title, it.url, it.snippet, "Google")
        }
    }

    private suspend fun bingSearch(query: String): List<SearchHit> {
        val html = get(WebSearchQueryBuilder.searchUrl("bing", query) + "&count=10")
        requireUnchallengedSearchPage(html, "Bing")
        return WebSearchHtmlParser.parseBingResults(html).map {
            SearchHit(it.title, it.url, it.snippet, "Bing")
        }
    }

    private suspend fun duckDuckGoSearch(query: String): List<SearchHit> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        var lastEndpointFailure: Exception? = null

        suspend fun fetchEndpoint(url: String, endpoint: String): String? = try {
            get(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val status = Regex("""HTTP\s+(403|429)""")
                .find(error.message.orEmpty())?.groupValues?.getOrNull(1)
            if (status != null) {
                throw SearchProviderChallengeException(
                    "DuckDuckGo throttled or refused the $endpoint endpoint (HTTP $status)"
                )
            }
            lastEndpointFailure = error
            null
        }

        val htmlEndpoint = fetchEndpoint(
            "https://html.duckduckgo.com/html/?q=$encoded",
            "HTML search"
        )
        if (htmlEndpoint != null) {
            requireUnchallengedSearchPage(htmlEndpoint, "DuckDuckGo")
            val htmlHits = WebSearchHtmlParser.parseDuckDuckGoResults(htmlEndpoint)
            if (htmlHits.isNotEmpty()) {
                return htmlHits.map { SearchHit(it.title, it.url, it.snippet, "DuckDuckGo") }
            }
        }

        // DuckDuckGo changes its full HTML markup periodically; the lightweight endpoint has a
        // different and often more stable result-link layout, so try it before declaring no data.
        val liteHtml = fetchEndpoint(
            "https://lite.duckduckgo.com/lite/?q=$encoded",
            "lightweight HTML search"
        )
        if (liteHtml != null) {
            requireUnchallengedSearchPage(liteHtml, "DuckDuckGo Lite")
            val liteHits = WebSearchHtmlParser.parseDuckDuckGoLiteResults(liteHtml)
            if (liteHits.isNotEmpty()) {
                return liteHits.map { SearchHit(it.title, it.url, it.snippet, "DuckDuckGo Lite") }
            }
        }

        if (htmlEndpoint == null && liteHtml == null && lastEndpointFailure != null) {
            throw IOException("Both DuckDuckGo search endpoints failed.", lastEndpointFailure)
        }
        return emptyList()
    }

    private fun unwrapSearchUrl(raw: String, engine: String): String {
        var value = WebSearchHtmlParser.cleanHtmlToText(raw, maxChars = 4_000)
        if (value.startsWith("//")) value = "https:$value"
        if (value.startsWith("/url?") || value.startsWith("/l/?")) {
            val prefix = if (engine == "bing") "https://www.bing.com" else if (engine == "duckduckgo") "https://duckduckgo.com" else "https://www.google.com"
            value = prefix + value
        }
        val parsed = runCatching { Uri.parse(value) }.getOrNull() ?: return ""
        val redirect = when (engine) {
            "google" -> parsed.getQueryParameter("q") ?: parsed.getQueryParameter("url")
            "duckduckgo" -> parsed.getQueryParameter("uddg")
            "bing" -> {
                val encoded = parsed.getQueryParameter("u").orEmpty()
                if (encoded.startsWith("a1")) {
                    runCatching {
                        String(Base64.decode(encoded.removePrefix("a1"), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
                    }.getOrNull()
                } else null
            }
            else -> null
        }
        if (!redirect.isNullOrBlank()) {
            value = redirect
        }
        val target = runCatching { Uri.parse(value) }.getOrNull() ?: return ""
        val host = target.host.orEmpty().lowercase()
        if (target.scheme !in setOf("http", "https") || host.isBlank()) return ""
        if (host == "google.com" || host.endsWith(".google.com") || host == "bing.com" ||
            host.endsWith(".bing.com") || host == "duckduckgo.com" || host.endsWith(".duckduckgo.com")) return ""
        return value.substringBefore('#')
    }

    private suspend fun wikipedia(query: String): String {
        val json = JSONObject(get("https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=5&srsearch=" + URLEncoder.encode(query, "UTF-8")))
        val items = json.optJSONObject("query")?.optJSONArray("search") ?: return ""
        if (items.length() == 0) return ""
        val out = StringBuilder("(Fallback source: Wikipedia)\n")
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val title = item.optString("title")
            out.append("${i + 1}. $title\n   https://en.wikipedia.org/wiki/${URLEncoder.encode(title.replace(' ', '_'), "UTF-8")}\n   ${clean(item.optString("snippet"))}\n")
        }
        return out.toString().trim()
    }

    private suspend fun imageSearch(query: String): WebToolResponse {
        if (query.isBlank()) return WebToolResponse("Tool error: empty image query")

        val encoded = URLEncoder.encode(query, "UTF-8")
        var activeSearchUrl = "https://www.bing.com/images/search?q=$encoded&form=HDRSC3&adlt=strict"
        var source = "bing-images"
        var hits = emptyList<ParsedWebImageHit>()

        val bingHtml = attempt { get(activeSearchUrl) }.orEmpty()
        hits = WebSearchHtmlParser.parseBingImageResults(bingHtml)

        // The async endpoint is a separate result payload. Keep it as a distinct fallback rather
        // than treating an HTTP 200 page with no parseable cards as an image-search success.
        if (hits.isEmpty()) {
            activeSearchUrl = "https://www.bing.com/images/async?q=$encoded&first=1&count=35&adlt=strict"
            source = "bing-images-async"
            val asyncHtml = attempt { get(activeSearchUrl) }.orEmpty()
            hits = WebSearchHtmlParser.parseBingImageResults(asyncHtml)
        }

        // Google Images exposes a second thumbnail layout when Bing changes its markup.
        if (hits.isEmpty()) {
            activeSearchUrl = "https://www.google.com/search?tbm=isch&q=$encoded&safe=active"
            source = "google-images"
            val googleHtml = attempt { get(activeSearchUrl) }.orEmpty()
            hits = WebSearchHtmlParser.parseGoogleImageResults(googleHtml)
        }

        val rich = hits.mapNotNull { hit ->
            val imageUrl = hit.imageUrl
            val previewUrl = hit.previewUrl.ifBlank { imageUrl }
            if (!RichResult.isHttpUrl(imageUrl) || !RichResult.isHttpUrl(previewUrl)) return@mapNotNull null
            val pageUrl = hit.pageUrl.ifBlank { imageUrl }
            RichResult.remote(
                title = hit.title.ifBlank { hostOf(pageUrl) },
                description = hit.description,
                url = pageUrl,
                previewUrl = previewUrl,
                sourceUrl = imageUrl,
                source = hostOf(pageUrl.ifBlank { imageUrl }),
                mimeType = "image/*",
                searchUrl = activeSearchUrl
            )?.takeIf { it.kind == "image" }
        }.distinctBy { it.sourceUrl.ifBlank { it.url } }.take(12)

        AppFileLogger.functionEvent(
            "WebSearch", "imageSearch", if (rich.isEmpty()) "EMPTY" else "SUCCESS",
            "source=$source parsedResults=${hits.size} previews=${rich.size} queryChars=${query.length}"
        )
        val output = if (rich.isEmpty()) {
            "Image search did not return any usable image previews for \"$query\" across Bing Images and Google Images. " +
                "This does not prove that no matching images exist. Try a more specific image description with the subject, setting, style or source domain. " +
                "For text-only source discovery, use browser_use action=search, or enable the separate Web search setting if web_search/web_fetch are needed."
        } else buildString {
            appendLine("Image search results for \"$query\" (source=$source):")
            rich.forEachIndexed { index, item ->
                appendLine("${index + 1}. ${item.title}")
                appendLine("   Source page: ${item.url}")
                if (item.sourceUrl.isNotBlank()) appendLine("   Image URL: ${item.sourceUrl}")
                if (item.description.isNotBlank()) appendLine("   ${item.description}")
            }
        }.trim()
        return WebToolResponse(output, rich)
    }

    private suspend fun videoSearch(query: String): WebToolResponse {
        if (query.isBlank()) return WebToolResponse("Tool error: empty video query")
        val searchUrl = "https://www.bing.com/videos/search?q=" + URLEncoder.encode(query, "UTF-8")
        val html = try {
            get(searchUrl)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return WebToolResponse("Video search failed: " + (error.message ?: "network error"))
        }
        val anchors = Regex("""(?is)<a\b[^>]*>.*?</a>""").findAll(html).toList()
        val rich = anchors.mapNotNull { match ->
            val opening = match.value.substringBefore('>')
            val classes = attribute(opening, "class")
            if (!classes.contains("mc_vtvc", true) && !match.value.contains("mc_vtvc_title", true)) {
                return@mapNotNull null
            }
            val url = attribute(opening, "href")
            if (!RichResult.isHttpUrl(url)) return@mapNotNull null
            val innerText = clean(match.value)
            val title = attribute(opening, "title").ifBlank { innerText }.ifBlank { Uri.parse(url).host.orEmpty() }
            val tailStart = match.range.last + 1
            val tail = html.substring(tailStart, minOf(html.length, tailStart + 3500))
            val imageTag = Regex("""(?is)<img\b[^>]*>""").find(tail)?.value.orEmpty()
            val thumb = attribute(imageTag, "src").ifBlank { attribute(imageTag, "data-src") }
            val description = clean(tail.substringBefore("</div>").take(1200)).take(300)
            RichResult.remote(
                title = title,
                description = description,
                url = url,
                previewUrl = thumb,
                source = hostOf(url),
                mimeType = "video/*",
                searchUrl = searchUrl
            )?.copy(kind = "video", extension = "video")
        }.distinctBy { it.url }.take(10).toMutableList()

        if (rich.isEmpty()) {
            val fallback = search("site:youtube.com/watch OR site:youtu.be $query video")
            val videos = parseDetailedResults(fallback).mapNotNull { (title, url, description) ->
                val id = youtubeId(url)
                RichResult.remote(
                    title = title,
                    description = description.ifBlank { "Video result" },
                    url = url,
                    previewUrl = id?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }.orEmpty(),
                    source = hostOf(url),
                    mimeType = "video/*",
                    searchUrl = searchUrl
                )?.copy(kind = "video", extension = "video")
            }.take(8)
            rich.addAll(videos)
        }
        val output = if (rich.isEmpty()) {
            "No video previews were returned for \"$query\". Try a different search phrase."
        } else buildString {
            appendLine("Video search results for \"$query\":")
            rich.forEachIndexed { index, item ->
                appendLine("${index + 1}. ${item.title}")
                appendLine("   ${item.url}")
                if (item.description.isNotBlank()) appendLine("   ${item.description}")
            }
        }.trim()
        return WebToolResponse(output, rich)
    }

    private suspend fun fileSearch(query: String, requestedType: String): WebToolResponse {
        if (query.isBlank()) return WebToolResponse("Tool error: empty file query")
        val allowed = setOf("pdf", "mp3", "apk", "docx", "xlsx", "pptx", "zip")
        val type = requestedType.lowercase().takeIf { it in allowed }
        val searchQuery = query + if (type == null) "" else " filetype:$type"
        val searchUrl = "https://www.bing.com/search?q=" + URLEncoder.encode(searchQuery, "UTF-8")
        val output = search(searchQuery)
        val results = parseDetailedResults(output).mapNotNull { (title, url, description) ->
            val ext = RichResult.extensionOf(url)
            if (ext !in allowed && ext !in setOf("doc", "xls", "ppt", "odt", "ods", "odp", "7z", "rar", "tar", "gz") && type == null) {
                return@mapNotNull null
            }
            // file_type narrows the search query; it does not prove that an extensionless URL is that format.
            val detectedType = ext
            RichResult.remote(
                title,
                description,
                url,
                source = hostOf(url),
                mimeType = RichResult.mimeFor(detectedType),
                searchUrl = searchUrl
            )?.copy(extension = detectedType)
        }.distinctBy { it.url }.take(12)
        val summary = if (results.isEmpty()) {
            output.ifBlank { "No direct file links were found for \"$query\". Try specifying PDF, MP3, APK or another exact format." }
        } else buildString {
            appendLine("File search results for \"$query\":")
            results.forEachIndexed { index, item ->
                val formatLabel = item.extension.takeIf { it.isNotBlank() }?.uppercase() ?: "format unconfirmed"
                appendLine("${index + 1}. ${item.title} ($formatLabel)")
                appendLine("   ${item.url}")
                if (item.description.isNotBlank()) appendLine("   ${item.description}")
            }
        }.trim()
        return WebToolResponse(summary, results)
    }

    private fun extractDirectFileResults(output: String): List<RichResult> =
        parseDetailedResults(output).mapNotNull { (title, url, description) ->
            val extension = RichResult.extensionOf(url)
            if (extension !in setOf("pdf", "mp3", "apk", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "zip", "7z", "rar", "csv", "odt", "ods", "odp")) {
                return@mapNotNull null
            }
            RichResult.remote(title, description, url, source = hostOf(url))
        }.distinctBy { it.url }.take(8)

    private fun parseDetailedResults(output: String): List<Triple<String, String, String>> =
        Regex("""(?m)^\d+\.\s+([^\r\n]+)\s*\r?\n\s*(https?://\S+)(?:\s*\r?\n\s*([^\r\n]+))?""")
            .findAll(output)
            .map { Triple(it.groupValues[1].trim(), it.groupValues[2].trim(), it.groupValues[3].trim()) }
            .toList()

    private fun attribute(tag: String, name: String): String =
        Regex("""(?is)\b${Regex.escape(name)}\s*=\s*(["'])(.*?)\1""")
            .find(tag)?.groupValues?.getOrNull(2)
            ?.let { WebSearchHtmlParser.cleanHtmlToText(it, maxChars = 2_000) }
            .orEmpty()

    private fun hostOf(url: String): String =
        runCatching { Uri.parse(url).host.orEmpty().removePrefix("www.") }.getOrDefault("")

    private fun youtubeId(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host.orEmpty().lowercase()
        return when {
            host.endsWith("youtu.be") -> uri.lastPathSegment
            host.contains("youtube.com") -> uri.getQueryParameter("v")
                ?: uri.pathSegments.dropWhile { it != "embed" && it != "shorts" }.getOrNull(1)
            else -> null
        }?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{6,20}")) }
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
        val text = WebSearchHtmlParser.cleanHtmlToText(html, maxChars = 12_000)
        return if (text.length > 12_000) text.take(12_000) + "\n[truncated]" else text.ifBlank { "The page has no readable text." }
    }
}
