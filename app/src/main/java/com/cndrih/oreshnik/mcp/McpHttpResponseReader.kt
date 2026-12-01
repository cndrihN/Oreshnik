package com.cndrih.oreshnik.mcp

import okhttp3.Response
import java.io.ByteArrayOutputStream

/** Shared bounded reader for untrusted provider and MCP HTTP response bodies. */
internal object McpHttpResponseReader {
    fun read(response: Response, maxBytes: Int, label: String): String {
        require(maxBytes in 1..(2 * 1024 * 1024)) { "Invalid HTTP response byte limit." }
        val body = response.body ?: return ""
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw IllegalStateException("$label exceeds the ${maxBytes / 1024} KB safety limit.")
        }
        val initialSize = if (contentLength > 0L) minOf(contentLength, 8_192L).toInt() else 8_192
        val output = ByteArrayOutputStream(initialSize)
        body.byteStream().use { input ->
            val buffer = ByteArray(8_192)
            var total = 0
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - total + 1))
                if (count < 0) break
                total += count
                if (total > maxBytes) {
                    throw IllegalStateException("$label exceeds the ${maxBytes / 1024} KB safety limit.")
                }
                output.write(buffer, 0, count)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }
}
