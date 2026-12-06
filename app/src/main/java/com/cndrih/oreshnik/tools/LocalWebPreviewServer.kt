package com.cndrih.oreshnik.tools

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class PreviewByteRange(val start: Long, val endInclusive: Long)

internal object PreviewByteRangeParser {
    fun parse(header: String, fileLength: Long): PreviewByteRange? {
        if (fileLength <= 0L || !header.startsWith("bytes=", ignoreCase = true)) return null
        val value = header.substringAfter('=').trim()
        if (value.isEmpty() || value.contains(',')) return null // multipart ranges are not supported
        val bounds = value.split('-', limit = 2)
        if (bounds.size != 2) return null
        val first = bounds[0].trim()
        val last = bounds[1].trim()
        return if (first.isEmpty()) {
            val suffixLength = last.toLongOrNull()?.takeIf { it > 0L } ?: return null
            val start = (fileLength - suffixLength).coerceAtLeast(0L)
            PreviewByteRange(start, fileLength - 1L)
        } else {
            val start = first.toLongOrNull()?.takeIf { it >= 0L && it < fileLength } ?: return null
            val requestedEnd = if (last.isEmpty()) fileLength - 1L else last.toLongOrNull() ?: return null
            if (requestedEnd < start) return null
            PreviewByteRange(start, requestedEnd.coerceAtMost(fileLength - 1L))
        }
    }
}

/**
 * Small read-only static preview server for a generated website.
 *
 * It binds exclusively to IPv4 loopback; it cannot expose project files to the LAN.
 * Only GET/HEAD are served. Hidden files, node_modules, private/secrets directories and common
 * secret files are never exposed, even when a project root is used as the document root. Standard
 * application vendor assets remain available so deployed PHP/JS/CSS bundles can preview correctly.
 */
class LocalWebPreviewServer(
    private val documentRoot: File,
    requestedPort: Int = 0
) : AutoCloseable {
    private val configuredPort = requestedPort
    val documentRootPath: String = documentRoot.canonicalPath
    @Volatile var didFallbackToEphemeralPort: Boolean = false
        private set
    private val running = AtomicBoolean(false)
    @Volatile private var workers: ExecutorService? = null
    @Volatile private var accessToken: String = ""
    @Volatile private var previewCookieName: String = ""
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    val port: Int
        get() = listener?.localPort ?: -1
    val isRunning: Boolean
        get() = running.get() && listener?.isClosed == false
    val url: String
        get() = "http://127.0.0.1:$port/" + accessToken + "/"

    init {
        require(requestedPort in 0..65535) { "Preview port must be between 0 and 65535." }
        require(requestedPort == 0 || requestedPort >= 1024) { "Preview ports below 1024 are not permitted." }
        val root = documentRoot.canonicalFile
        require(root.isDirectory) { "Website preview folder does not exist." }
        require(File(root, "index.html").isFile) { "Website preview folder must contain an index.html entry point." }
    }

    @Synchronized
    fun start(): Int {
        check(!isRunning) { "Website preview server is already running." }
        // An accept-loop failure can leave a listener open while running=false. Release it
        // before attempting another bind so restart does not leak the previous port.
        if (listener?.isClosed == false) close()
        didFallbackToEphemeralPort = false
        val bindAddress = InetAddress.getByName("127.0.0.1")
        val socket = try {
            ServerSocket(configuredPort, 24, bindAddress)
        } catch (error: BindException) {
            if (configuredPort == 0) throw error
            // A requested development port may already be used by another local tool or app.
            // Keep the preview usable without binding anything beyond loopback.
            didFallbackToEphemeralPort = true
            ServerSocket(0, 24, bindAddress)
        }
        socket.soTimeout = 0
        val workerPool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "oreshnik-web-preview-worker").apply { isDaemon = true }
        }
        val token = UUID.randomUUID().toString().replace("-", "") +
            UUID.randomUUID().toString().replace("-", "")
        accessToken = token
        // Cookie names are unique per running preview (including its port). Cookies are not
        // port-scoped by browsers, so a shared constant lets simultaneous previews overwrite
        // each other's capability cookie in the WebView cookie jar.
        previewCookieName = "OreshnikPreview_" + socket.localPort + "_" + token.take(10)
        workers = workerPool
        listener = socket
        running.set(true)
        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = socket.accept()
                    workerPool.execute { handle(client) }
                } catch (error: Exception) {
                    if (running.get()) {
                        // Brief listener failures are surfaced by the status call; do not spin.
                        running.set(false)
                    }
                    break
                }
            }
        }, "oreshnik-web-preview-accept").apply {
            isDaemon = true
            start()
        }
        return socket.localPort
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            runCatching {
                client.soTimeout = 5000
                val input = BufferedInputStream(client.getInputStream())
                val output = BufferedOutputStream(client.getOutputStream())
                val reader = InputStreamReader(input, StandardCharsets.ISO_8859_1)
                val requestLine = readHttpLine(reader, 8192) ?: return@runCatching
                val parts = requestLine.split(' ', limit = 3)
                if (parts.size != 3 || !parts[2].startsWith("HTTP/")) {
                    respond(output, 400, "Bad Request", "Invalid request.".toByteArray(), "text/plain; charset=utf-8", false)
                    return@runCatching
                }
                val method = parts[0].uppercase()
                if (method != "GET" && method != "HEAD") {
                    drainHeaders(reader)
                    respond(output, 405, "Method Not Allowed", "Only GET and HEAD are supported.".toByteArray(),
                        "text/plain; charset=utf-8", method == "HEAD", extraHeaders = "Allow: GET, HEAD\r\n")
                    return@runCatching
                }
                val requestHeaders = readHeaders(reader)
                val uri = runCatching { URI(parts[1]) }.getOrNull()
                val rawPath = uri?.rawPath?.ifBlank { "/" }
                if (rawPath == null) {
                    respond(output, 400, "Bad Request", "Invalid path.".toByteArray(), "text/plain; charset=utf-8", method == "HEAD")
                    return@runCatching
                }
                // URLDecoder normally treats '+' as a form-space; preserve literal plus signs in URL paths.
                val decoded = runCatching { URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8") }.getOrNull()
                if (decoded == null || decoded.indexOf('\u0000') >= 0) {
                    respond(output, 400, "Bad Request", "Invalid path encoding.".toByteArray(), "text/plain; charset=utf-8", method == "HEAD")
                    return@runCatching
                }
                val tokenPrefix = "/" + accessToken
                val pathAuthorized = accessToken.isNotBlank() &&
                    (decoded == tokenPrefix || decoded.startsWith(tokenPrefix + "/"))
                val cookieAuthorized = requestHeaders["cookie"].orEmpty()
                    .split(';')
                    .map { it.trim() }
                    .any { it == previewCookieName + "=" + accessToken }
                if (!pathAuthorized && !cookieAuthorized) {
                    respond(output, 404, "Not Found", "Not found.".toByteArray(), "text/plain; charset=utf-8", method == "HEAD")
                    return@runCatching
                }
                // Tokenized entry URL sets an app-scoped capability cookie. Root-relative assets
                // can then resolve normally without publishing the secret URL prefix in HTML.
                val appPath = if (pathAuthorized) decoded.removePrefix(tokenPrefix).ifBlank { "/" } else decoded
                val pathSegments = appPath.split('/').filter { it.isNotBlank() }
                if (pathSegments.any(::isBlockedSegment)) {
                    respond(output, 404, "Not Found", "Not found.".toByteArray(), "text/plain; charset=utf-8", method == "HEAD")
                    return@runCatching
                }
                val root = documentRoot.canonicalFile
                val requested = File(root, appPath.removePrefix("/").ifBlank { "." }).canonicalFile
                if (!isInsideRoot(root, requested)) {
                    respond(output, 403, "Forbidden", "Forbidden.".toByteArray(), "text/plain; charset=utf-8", method == "HEAD")
                    return@runCatching
                }
                val canonicalRequestedSegments = requested.relativeTo(root).path
                    .split(File.separatorChar).filter { it.isNotBlank() }
                if (canonicalRequestedSegments.any(::isBlockedSegment)) {
                    respond(output, 404, "Not Found", "Not found.".toByteArray(), "text/plain; charset=utf-8", method == "HEAD")
                    return@runCatching
                }
                val target = when {
                    requested.isDirectory -> File(requested, "index.html").canonicalFile
                    requested.isFile -> requested
                    // Missing assets must stay 404; only extensionless client routes get SPA fallback.
                    requested.extension.isNotBlank() -> {
                        respond(output, 404, "Not Found", "Not found.".toByteArray(),
                            "text/plain; charset=utf-8", method == "HEAD")
                        return@runCatching
                    }
                    else -> File(root, "index.html").canonicalFile
                }
                val canonicalTargetSegments = target.relativeTo(root).path
                    .split(File.separatorChar).filter { it.isNotBlank() }
                if (!isInsideRoot(root, target) || !target.isFile || blockedFile(target) ||
                    canonicalTargetSegments.any(::isBlockedSegment)) {
                    respond(output, 404, "Not Found", "Not found.".toByteArray(), "text/plain; charset=utf-8", method == "HEAD")
                    return@runCatching
                }
                val mime = mimeType(target.extension)
                val length = target.length()
                val rangeHeader = requestHeaders["range"]
                val byteRange = if (rangeHeader.isNullOrBlank()) null else PreviewByteRangeParser.parse(rangeHeader, length)
                if (!rangeHeader.isNullOrBlank() && byteRange == null) {
                    respond(
                        output, 416, "Range Not Satisfiable",
                        "Requested byte range is not satisfiable.".toByteArray(),
                        "text/plain; charset=utf-8", method == "HEAD",
                        extraHeaders = "Accept-Ranges: bytes\r\nContent-Range: bytes */$length\r\n"
                    )
                    return@runCatching
                }
                val firstByte = byteRange?.start ?: 0L
                val lastByte = byteRange?.endInclusive ?: (length - 1L)
                val responseLength = if (length == 0L) 0L else (lastByte - firstByte + 1L).coerceAtLeast(0L)
                val status = if (byteRange == null) "200 OK" else "206 Partial Content"
                val rangeHeaders = buildString {
                    append("Accept-Ranges: bytes\r\n")
                    if (byteRange != null) append("Content-Range: bytes $firstByte-$lastByte/$length\r\n")
                }
                output.write(
                    ("HTTP/1.1 $status\r\n" +
                        "Content-Type: $mime\r\n" +
                        "Content-Length: $responseLength\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "X-Content-Type-Options: nosniff\r\n" +
                        "Referrer-Policy: no-referrer\r\n" +
                        "Set-Cookie: " + previewCookieName + "=" + accessToken + "; Path=/; HttpOnly; SameSite=Strict\r\n" +
                        rangeHeaders +
                        "Connection: close\r\n\r\n").toByteArray(StandardCharsets.ISO_8859_1)
                )
                if (method == "GET" && responseLength > 0L) {
                    RandomAccessFile(target, "r").use { fileInput ->
                        fileInput.seek(firstByte)
                        var remaining = responseLength
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (remaining > 0L) {
                            val count = fileInput.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            remaining -= count
                        }
                    }
                }
                output.flush()
            }.onFailure {
                // A client can close the socket during page navigation; this is normal.
            }
        }
    }

    private fun readHttpLine(reader: InputStreamReader, maxChars: Int): String? {
        val output = StringBuilder()
        while (output.length < maxChars) {
            val value = reader.read()
            if (value < 0) return if (output.isEmpty()) null else output.toString()
            if (value == '\n'.code) break
            if (value != '\r'.code) output.append(value.toChar())
        }
        if (output.length >= maxChars) throw IllegalArgumentException("HTTP request line is too long.")
        return output.toString()
    }

    private fun drainHeaders(reader: InputStreamReader) {
        readHeaders(reader)
    }

    private fun readHeaders(reader: InputStreamReader): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        var total = 0
        while (total < 16384) {
            val line = readHttpLine(reader, 4096) ?: return headers
            total += line.length
            if (line.isEmpty()) return headers
            val separator = line.indexOf(':')
            if (separator > 0) {
                val name = line.substring(0, separator).trim().lowercase()
                val value = line.substring(separator + 1).trim()
                if (name.isNotBlank()) {
                    headers[name] = if (headers[name].isNullOrBlank()) value else headers[name] + ", " + value
                }
            }
        }
        throw IllegalArgumentException("HTTP headers are too large.")
    }

    private fun respond(
        output: BufferedOutputStream,
        status: Int,
        reason: String,
        body: ByteArray,
        mime: String,
        headOnly: Boolean,
        extraHeaders: String = ""
    ) {
        output.write(
            ("HTTP/1.1 $status $reason\r\n" +
                "Content-Type: $mime\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "X-Content-Type-Options: nosniff\r\n" +
                extraHeaders +
                "Connection: close\r\n\r\n").toByteArray(StandardCharsets.ISO_8859_1)
        )
        if (!headOnly) output.write(body)
        output.flush()
    }

    private fun isInsideRoot(root: File, candidate: File): Boolean =
        candidate.path == root.path || candidate.path.startsWith(root.path + File.separator)

    private fun isBlockedSegment(segment: String): Boolean {
        val value = segment.lowercase()
        return value.startsWith(".") ||
            value in setOf("node_modules", "secrets", "private", "credentials")
    }

    private fun blockedFile(file: File): Boolean {
        val name = file.name.lowercase()
        return name.startsWith(".") ||
            name in setOf("local.properties", "keystore", "credentials.json", "secrets.json") ||
            name.endsWith(".keystore") || name.endsWith(".jks") || name.endsWith(".p12") ||
            name.endsWith(".pem") || name.endsWith(".key")
    }

    private fun mimeType(extension: String): String = when (extension.lowercase()) {
        "html", "htm" -> "text/html; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "js", "mjs" -> "text/javascript; charset=utf-8"
        "json", "map" -> "application/json; charset=utf-8"
        "txt", "md" -> "text/plain; charset=utf-8"
        "xml" -> "application/xml; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "avif" -> "image/avif"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "ico" -> "image/x-icon"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "wasm" -> "application/wasm"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    @Synchronized
    override fun close() {
        running.set(false)
        runCatching { listener?.close() }
        listener = null
        workers?.shutdownNow()
        workers = null
        accessToken = ""
        previewCookieName = ""
        runCatching { acceptThread?.join(1000) }
        acceptThread = null
    }

    companion object {
        private const val DEFAULT_BUFFER_SIZE = 32 * 1024

    }
}
