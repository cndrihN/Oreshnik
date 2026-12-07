package com.cndrih.oreshnik.tools

import java.net.URI
import java.net.URLDecoder
import java.util.Base64

internal data class ParsedWebSearchHit(
    val title: String,
    val url: String,
    val snippet: String
)

internal data class ParsedWebImageHit(
    val title: String,
    val description: String,
    val pageUrl: String,
    val imageUrl: String,
    val previewUrl: String
)

/**
 * Dependency-free parsers for public search HTML. Search sites frequently change CSS
 * classes, so each provider has its primary selector plus a conservative alternate selector.
 * Only absolute public HTTP(S) result URLs are returned; the network layer still applies DNS
 * and connected-socket private-address guards when a result is later fetched.
 */
internal object WebSearchHtmlParser {
    private data class Anchor(
        val attributes: String,
        val innerHtml: String,
        val fullHtml: String
    )

    private val anchorRegex = Regex("""(?is)<a\b([^>]*)>(.*?)</a\s*>""")
    private val headingRegex = Regex("""(?is)<h[23]\b[^>]*>(.*?)</h[23]>""")
    private val snippetRegex = Regex(
        """(?is)<(?:p|div)[^>]*class=["'][^"']*(?:snippet|result__snippet|b_caption|VwiC3b|IsZvec|yXK7lf)[^"']*["'][^>]*>(.*?)</(?:p|div)>"""
    )
    private val blockedSearchHosts = setOf(
        "google.com", "www.google.com", "bing.com", "www.bing.com",
        "duckduckgo.com", "www.duckduckgo.com", "html.duckduckgo.com",
        "search.brave.com"
    )
    /**
     * Distinguishes a provider's anti-automation/interstitial response from a real search
     * page with zero parsed results. These markers are intentionally specific to avoid
     * treating ordinary result-page references to CAPTCHA as a block.
     */
    fun detectSearchChallengeReason(html: String, engine: String): String? {
        if (html.isBlank()) return null
        val normalized = html.lowercase()
        val reason = when {
            normalized.contains("our systems have detected unusual traffic") ||
                normalized.contains("unusual traffic from your computer network") ||
                normalized.contains("automated requests from your computer network") ||
                normalized.contains("before you continue to google") ->
                "Google returned an unusual-traffic verification page"
            normalized.contains("duckduckgo.com/anomaly.js") ||
                normalized.contains("anomaly.js?") ||
                (normalized.contains("duckduckgo") && normalized.contains("automated requests") &&
                    normalized.contains("captcha")) ->
                "DuckDuckGo returned an automated-access challenge"
            normalized.contains("please solve the puzzle") ||
                normalized.contains("verify that you are a human") ||
                normalized.contains("verify you're human") ||
                normalized.contains("complete the security check") ||
                normalized.contains("challenge-form") ->
                engine.replaceFirstChar { it.uppercase() } + " returned a human-verification challenge"
            normalized.contains("g-recaptcha") && normalized.contains("unusual traffic") ->
                engine.replaceFirstChar { it.uppercase() } + " returned a CAPTCHA verification page"
            else -> null
        }
        return reason
    }


    fun parseGoogleResults(html: String): List<ParsedWebSearchHit> {
        val anchors = anchors(html)
        val primary = anchors.mapNotNull { anchor ->
            val heading = headingRegex.find(anchor.innerHtml)?.groupValues?.getOrNull(1)
                ?: return@mapNotNull null
            buildHit(anchor, clean(heading), "google", html)
        }
        return (primary + parseConservativeAnchors(anchors, "google"))
            .distinctBy { it.url }
            .take(12)
    }

    fun parseBingResults(html: String): List<ParsedWebSearchHit> {
        val blocks = Regex(
            """(?is)<li\b[^>]*class=["'][^"']*\bb_algo\b[^"']*["'][^>]*>.*?</li\s*>"""
        ).findAll(html).map { it.value }.toList()
        val primary = blocks.flatMap { block ->
            // Bing places the result anchor inside the heading (h2 > a), unlike Google which
            // commonly places the heading inside the anchor. Parse the whole heading first.
            val headingHtml = headingRegex.find(block)?.groupValues?.getOrNull(1)
            val headingAnchors = headingHtml?.let(::anchors).orEmpty()
            if (headingAnchors.isNotEmpty()) {
                headingAnchors.mapNotNull { anchor ->
                    buildHit(anchor, clean(headingHtml.orEmpty()), "bing", block)
                }
            } else {
                anchors(block).mapNotNull { anchor ->
                    val heading = headingRegex.find(anchor.innerHtml)?.groupValues?.getOrNull(1)
                        ?: return@mapNotNull null
                    buildHit(anchor, clean(heading), "bing", block)
                }
            }
        }
        return (primary + parseConservativeAnchors(anchors(html), "bing"))
            .distinctBy { it.url }
            .take(12)
    }

    fun parseDuckDuckGoResults(html: String): List<ParsedWebSearchHit> {
        val candidates = anchors(html).filter { anchor ->
            val classes = attribute(anchor.attributes, "class").lowercase()
            classes.contains("result__a") || classes.contains("result-link") ||
                classes.contains("result-header")
        }
        val primary = candidates.mapNotNull { anchor ->
            val title = headingRegex.find(anchor.innerHtml)?.groupValues?.getOrNull(1)
                ?.let(::clean) ?: clean(anchor.innerHtml)
            buildHit(anchor, title, "duckduckgo", html)
        }
        return (primary + parseConservativeAnchors(anchors(html), "duckduckgo"))
            .distinctBy { it.url }
            .take(12)
    }

    /** DuckDuckGo's lightweight HTML endpoint uses a simpler nofollow result-link layout. */
    fun parseDuckDuckGoLiteResults(html: String): List<ParsedWebSearchHit> {
        val candidates = anchors(html).filter { anchor ->
            val classes = attribute(anchor.attributes, "class").lowercase()
            val rel = attribute(anchor.attributes, "rel").lowercase()
            classes.contains("result-link") || rel.split(Regex("\\s+")).contains("nofollow")
        }
        return candidates.mapNotNull { anchor ->
            val heading = headingRegex.find(anchor.innerHtml)?.groupValues?.getOrNull(1)
            val title = heading?.let(::clean) ?: clean(anchor.innerHtml)
            buildHit(anchor, title, "duckduckgo", html)
        }.distinctBy { it.url }.take(12)
    }

    /** Google Images exposes raster thumbnails inside image-result anchors. */
    fun parseGoogleImageResults(html: String): List<ParsedWebImageHit> {
        val found = anchors(html).mapNotNull { anchor ->
            val classes = attribute(anchor.attributes, "class").lowercase()
            val imageTag = Regex("""(?is)<img\b[^>]*>""").find(anchor.innerHtml)?.value.orEmpty()
            if (imageTag.isBlank()) return@mapNotNull null
            val rawHref = attribute(anchor.attributes, "href")
            val isImageResult = classes.contains("wXeWr", true) ||
                classes.contains("rg_i", true) || classes.contains("VFACy", true) ||
                rawHref.contains("imgurl=", ignoreCase = true) ||
                !attribute(imageTag, "data-iurl").isBlank()
            if (!isImageResult) return@mapNotNull null
            val imageUrl = firstHttpUrl(
                attribute(imageTag, "data-iurl"),
                attribute(imageTag, "data-src"),
                attribute(imageTag, "data-lazy-src"),
                attribute(imageTag, "src")
            )
            if (imageUrl.isBlank()) return@mapNotNull null
            val params = runCatching { URI(rawHref) }.getOrNull()?.rawQuery.orEmpty()
                .split("&").mapNotNull { part ->
                    val pieces = part.split("=", limit = 2)
                    pieces.firstOrNull()?.let { key ->
                        key to runCatching { URLDecoder.decode(pieces.getOrElse(1) { "" }, "UTF-8") }
                            .getOrDefault("")
                    }
                }.toMap()
            val pageUrl = firstHttpUrl(
                params["imgrefurl"].orEmpty(),
                unwrapUrl(rawHref, "google"),
                imageUrl
            )
            val originalImage = firstHttpUrl(
                params["imgurl"].orEmpty(),
                attribute(imageTag, "data-iurl"),
                imageUrl
            )
            // Keep Google's thumbnail and full-resolution image distinct. data-iurl/imgurl
            // are commonly the original asset, while src/data-src are the preview candidate.
            val previewImage = firstHttpUrl(
                attribute(imageTag, "data-src"),
                attribute(imageTag, "data-lazy-src"),
                attribute(imageTag, "src"),
                originalImage
            )
            val alt = clean(attribute(imageTag, "alt"))
            val title = alt.ifBlank { clean(anchor.innerHtml) }.ifBlank { hostOf(pageUrl) }
            ParsedWebImageHit(
                title = title,
                description = alt,
                pageUrl = pageUrl,
                imageUrl = originalImage,
                previewUrl = previewImage
            )
        }
        return found.distinctBy { it.imageUrl }.take(20)
    }

    /**
     * Bing usually embeds image metadata in an m JSON attribute on a.iusc. Alternate
     * layouts expose data-m/data-murl or a lazy-loaded img inside the result anchor.
     */
    fun parseBingImageResults(html: String): List<ParsedWebImageHit> {
        val found = anchors(html).mapNotNull { anchor ->
            val classes = attribute(anchor.attributes, "class").lowercase()
            val metadataRaw = attribute(anchor.attributes, "m")
                .ifBlank { attribute(anchor.attributes, "data-m") }
            val metadata = parseJsonMetadata(metadataRaw)
            val imageTag = Regex("""(?is)<img\b[^>]*>""").find(anchor.innerHtml)?.value.orEmpty()

            val imageUrl = firstHttpUrl(
                metadata?.optString("murl").orEmpty(),
                attribute(anchor.attributes, "data-murl"),
                attribute(imageTag, "data-src"),
                attribute(imageTag, "data-lazy-src"),
                attribute(imageTag, "src")
            )
            if (imageUrl.isBlank()) return@mapNotNull null
            if (classes.isBlank() && metadataRaw.isBlank() && imageTag.isBlank()) return@mapNotNull null

            val pageUrl = firstHttpUrl(
                metadata?.optString("purl").orEmpty(),
                unwrapUrl(attribute(anchor.attributes, "href"), "bing"),
                imageUrl
            )
            val previewUrl = firstHttpUrl(
                metadata?.optString("turl").orEmpty(),
                attribute(imageTag, "data-src"),
                attribute(imageTag, "data-lazy-src"),
                attribute(imageTag, "src"),
                imageUrl
            )
            val title = clean(
                metadata?.optString("t").orEmpty()
                    .ifBlank { metadata?.optString("desc").orEmpty() }
                    .ifBlank { attribute(imageTag, "alt") }
                    .ifBlank { anchor.innerHtml }
            )
            val description = clean(metadata?.optString("desc").orEmpty())
            ParsedWebImageHit(
                title = title.ifBlank { hostOf(pageUrl) },
                description = description,
                pageUrl = pageUrl,
                imageUrl = imageUrl,
                previewUrl = previewUrl
            )
        }
        return found.distinctBy { it.imageUrl }.take(20)
    }

    private fun parseConservativeAnchors(
        anchors: List<Anchor>,
        engine: String
    ): List<ParsedWebSearchHit> = anchors.mapNotNull { anchor ->
        val classes = attribute(anchor.attributes, "class").lowercase()
        val hasResultMarker = classes.contains("result") || classes.contains("b_algo") ||
            classes.contains("result-header")
        val hasHeading = headingRegex.containsMatchIn(anchor.innerHtml)
        if (!hasResultMarker && !hasHeading) return@mapNotNull null
        val title = headingRegex.find(anchor.innerHtml)?.groupValues?.getOrNull(1)
            ?.let(::clean) ?: clean(anchor.innerHtml)
        buildHit(anchor, title, engine, anchor.fullHtml)
    }

    private fun buildHit(
        anchor: Anchor,
        title: String,
        engine: String,
        contextHtml: String
    ): ParsedWebSearchHit? {
        val url = unwrapUrl(attribute(anchor.attributes, "href"), engine)
        if (url.isBlank() || title.isBlank()) return null
        val anchorOffset = contextHtml.indexOf(anchor.fullHtml)
        val localContext = if (anchorOffset >= 0) {
            val from = (anchorOffset - 120).coerceAtLeast(0)
            val until = (anchorOffset + anchor.fullHtml.length + 2200).coerceAtMost(contextHtml.length)
            contextHtml.substring(from, until)
        } else contextHtml
        val snippets = snippetRegex.findAll(localContext).map { clean(it.groupValues[1]) }
            .firstOrNull { it.isNotBlank() }
            ?: Regex("""(?is)<p\b[^>]*>(.*?)</p>""").findAll(localContext)
                .map { clean(it.groupValues[1]) }.firstOrNull { it.isNotBlank() }
                .orEmpty()
        return ParsedWebSearchHit(title.take(300), url, snippets.take(900))
    }

    private fun anchors(html: String): List<Anchor> = anchorRegex.findAll(html).map { match ->
        Anchor(match.groupValues[1], match.groupValues[2], match.value)
    }.toList()

    private fun parseJsonMetadata(raw: String): org.json.JSONObject? {
        if (raw.isBlank()) return null
        val decoded = decodeEntities(raw)
        return runCatching { org.json.JSONObject(decoded) }.getOrNull()
    }

    private fun attribute(source: String, name: String): String =
        Regex("""(?is)\b${Regex.escape(name)}\s*=\s*(["'])(.*?)\1""")
            .find(source)?.groupValues?.getOrNull(2)
            ?.let(::decodeEntities)
            .orEmpty()
            .trim()

    /**
     * Converts untrusted HTML to readable text without backtracking HTML regexes or
     * recursive framework HTML parsing. Suppressed elements are skipped with a forward
     * scan; an unclosed script/style-like element causes the remaining tail to be ignored.
     */
    fun cleanHtmlToText(value: String, maxChars: Int = 12_000): String {
        if (value.isEmpty() || maxChars <= 0) return ""
        val output = StringBuilder(minOf(value.length, maxChars))
        val suppressedTags = setOf("script", "style", "noscript", "svg", "nav", "footer", "header")
        fun appendSpace() {
            // Markup separators and source whitespace must not consume the text budget.
            if ((output.isEmpty() || output.last() != ' ') && output.length < maxChars) output.append(' ')
        }
        fun appendTextCharacter(character: Char) {
            if (character.isWhitespace()) appendSpace()
            else if (output.length < maxChars) output.append(character)
        }

        var index = 0
        while (index < value.length) {
            if (value[index] != '<') {
                appendTextCharacter(value[index])
                index++
                continue
            }

            if (value.startsWith("<!--", index)) {
                val commentEnd = value.indexOf("-->", index + 4)
                if (commentEnd < 0) break
                appendSpace()
                index = commentEnd + 3
                continue
            }

            var cursor = index + 1
            while (cursor < value.length && value[cursor].isWhitespace()) cursor++
            val closing = cursor < value.length && value[cursor] == '/'
            if (closing) cursor++
            while (cursor < value.length && value[cursor].isWhitespace()) cursor++
            if (cursor >= value.length || !value[cursor].isLetter()) {
                appendTextCharacter('<')
                index++
                continue
            }

            val nameStart = cursor
            while (cursor < value.length &&
                (value[cursor].isLetterOrDigit() || value[cursor] == '-' || value[cursor] == ':')
            ) cursor++
            val tagName = value.substring(nameStart, cursor).lowercase()
            val tagEnd = value.indexOf('>', cursor)
            if (tagEnd < 0) {
                appendSpace()
                break
            }

            if (!closing && tagName in suppressedTags) {
                val closeStart = findClosingTag(value, tagName, tagEnd + 1)
                if (closeStart < 0) break
                val closeEnd = value.indexOf('>', closeStart + tagName.length + 2)
                if (closeEnd < 0) break
                appendSpace()
                index = closeEnd + 1
            } else {
                appendSpace()
                index = tagEnd + 1
            }
        }

        return decodeEntities(output.toString()).replace(Regex("\\s+"), " ").trim().take(maxChars)
    }

    private fun findClosingTag(source: String, name: String, fromIndex: Int): Int {
        var cursor = fromIndex
        val prefix = "</$name"
        while (cursor < source.length) {
            val candidate = source.indexOf(prefix, cursor, ignoreCase = true)
            if (candidate < 0) return -1
            val afterName = candidate + prefix.length
            if (afterName >= source.length ||
                source[afterName].isWhitespace() || source[afterName] == '>' || source[afterName] == '/'
            ) return candidate
            cursor = afterName
        }
        return -1
    }

    private fun clean(value: String): String = cleanHtmlToText(value)

    /** Binary and archive responses are not text pages; do not decode them as UTF-8. */
    fun isTextualContentType(value: String?): Boolean {
        if (value.isNullOrBlank()) return true // Legacy search endpoints may omit this header; sniff the body too.
        val mime = value.substringBefore(';').trim().lowercase()
        if (mime.startsWith("text/")) return true
        return mime in setOf(
            "application/json", "application/xhtml+xml", "application/xml",
            "application/javascript", "application/x-javascript", "application/ecmascript",
            "application/rss+xml", "application/atom+xml"
        ) || mime.endsWith("+json") || mime.endsWith("+xml")
    }

    /** Best-effort signature check for common binary content when servers omit MIME headers. */
    fun isLikelyBinaryPayload(bytes: ByteArray): Boolean {
        fun startsWith(vararg signature: Int): Boolean =
            bytes.size >= signature.size && signature.indices.all { (bytes[it].toInt() and 0xff) == signature[it] }

        if (startsWith(0x25, 0x50, 0x44, 0x46, 0x2d)) return true // PDF
        if (startsWith(0x50, 0x4b, 0x03, 0x04) || startsWith(0x50, 0x4b, 0x05, 0x06) ||
            startsWith(0x50, 0x4b, 0x07, 0x08)) return true // ZIP and Office Open XML
        if (startsWith(0x1f, 0x8b) || startsWith(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07)) return true // gzip / RAR
        if (startsWith(0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c)) return true // 7z
        if (startsWith(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) ||
            startsWith(0xff, 0xd8, 0xff) || startsWith(0x47, 0x49, 0x46, 0x38, 0x37, 0x61) ||
            startsWith(0x47, 0x49, 0x46, 0x38, 0x39, 0x61)) return true // PNG / JPEG / GIF
        if (startsWith(0x7f, 0x45, 0x4c, 0x46) ||
            startsWith(0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1)) return true // ELF / OLE
        return bytes.size >= 8 &&
            bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte() // ISO Base Media / MP4
    }

    private fun decodeEntities(value: String): String {
        var decoded = value
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#34;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
            .replace("&apos;", "'", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&nbsp;", " ", ignoreCase = true)
        decoded = Regex("""&#(x[0-9a-fA-F]+|[0-9]{1,7});""").replace(decoded) { match ->
            val raw = match.groupValues[1]
            val point = runCatching {
                if (raw.startsWith("x", true)) raw.substring(1).toInt(16) else raw.toInt()
            }.getOrDefault(0xfffd)
            if (point in 1..0x10ffff) String(Character.toChars(point)) else " "
        }
        return decoded
    }

    private fun unwrapUrl(raw: String, engine: String): String {
        var value = decodeEntities(raw).trim()
        if (value.isBlank() || value.startsWith("javascript:", true) || value.startsWith("data:", true)) return ""
        if (value.startsWith("//")) value = "https:$value"
        if (value.startsWith("/")) {
            val prefix = when (engine) {
                "google" -> "https://www.google.com"
                "bing" -> "https://www.bing.com"
                else -> "https://duckduckgo.com"
            }
            value = prefix + value
        }
        var uri = runCatching { URI(value) }.getOrNull() ?: return ""
        val host = uri.host.orEmpty().lowercase()
        val query = uri.rawQuery.orEmpty().split("&").mapNotNull { part ->
            val pieces = part.split("=", limit = 2)
            pieces.getOrNull(0)?.let { key ->
                key to runCatching { URLDecoder.decode(pieces.getOrElse(1) { "" }, "UTF-8") }.getOrDefault("")
            }
        }.toMap()
        val redirect = when (engine) {
            "google" -> query["q"] ?: query["url"]
            "duckduckgo" -> query["uddg"]
            "bing" -> query["u"]?.takeIf { it.startsWith("a1") }?.let { encoded ->
                runCatching {
                    String(Base64.getUrlDecoder().decode(encoded.removePrefix("a1")), Charsets.UTF_8)
                }.getOrNull()
            }
            else -> null
        }
        if (!redirect.isNullOrBlank()) {
            value = redirect
            uri = runCatching { URI(value) }.getOrNull() ?: return ""
        }
        val targetHost = uri.host.orEmpty().lowercase()
        if (uri.scheme !in setOf("http", "https") || targetHost.isBlank() || uri.userInfo != null) return ""
        if (targetHost in blockedSearchHosts || blockedSearchHosts.any { targetHost.endsWith(".$it") }) return ""
        if (host.isBlank() && targetHost.isBlank()) return ""
        return uri.toASCIIString().substringBefore('#')
    }

    private fun firstHttpUrl(vararg values: String): String =
        values.firstNotNullOfOrNull { value ->
            val candidate = decodeEntities(value).trim()
            val uri = runCatching { URI(candidate) }.getOrNull()
            candidate.takeIf {
                uri != null && uri.scheme in setOf("http", "https") &&
                    !uri.host.isNullOrBlank() && uri.userInfo == null
            }
        }.orEmpty()

    private fun hostOf(url: String): String =
        runCatching { URI(url).host.orEmpty().removePrefix("www.") }.getOrDefault("")
}
