package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URL

class LocalWebPreviewServerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun servesWebsiteFilesOnlyOnLoopbackAndStopsCleanly() {
        val root = temporaryFolder.newFolder("site")
        root.resolve("index.html").writeText("<!doctype html><title>Oreshnik Preview</title>")
        root.resolve("app.css").writeText("body{margin:0}")
        root.resolve(".env").writeText("API_KEY=must-not-be-served")
        val server = LocalWebPreviewServer(root, 0)

        try {
            val port = server.start()
            assertTrue(server.isRunning)
            assertTrue(server.url.startsWith("http://127.0.0.1:"))

            val page = URL(server.url).openConnection() as HttpURLConnection
            page.connectTimeout = 3000
            page.readTimeout = 3000
            assertEquals(200, page.responseCode)
            assertTrue(page.getHeaderField("Content-Type").startsWith("text/html"))
            assertTrue(page.inputStream.bufferedReader().use { it.readText() }.contains("Oreshnik Preview"))
            page.disconnect()

            val asset = URL("http://127.0.0.1:$port/app.css").openConnection() as HttpURLConnection
            asset.connectTimeout = 3000
            asset.readTimeout = 3000
            assertEquals(200, asset.responseCode)
            assertTrue(asset.inputStream.bufferedReader().use { it.readText() }.contains("margin:0"))
            asset.disconnect()

            val secret = URL("http://127.0.0.1:$port/.env").openConnection() as HttpURLConnection
            secret.connectTimeout = 3000
            secret.readTimeout = 3000
            assertEquals(404, secret.responseCode)
            secret.disconnect()

            val head = URL(server.url).openConnection() as HttpURLConnection
            head.requestMethod = "HEAD"
            head.connectTimeout = 3000
            head.readTimeout = 3000
            assertEquals(200, head.responseCode)
            assertEquals(0L, head.inputStream.use { it.readBytes().size.toLong() })
            head.disconnect()
        } finally {
            server.close()
        }

        assertFalse(server.isRunning)
        assertEquals(-1, server.port)
    }

    @Test
    fun requiresAnIndexHtmlEntryPoint() {
        val root = temporaryFolder.newFolder("empty-site")
        root.resolve("readme.txt").writeText("not a web root")
        val error = runCatching { LocalWebPreviewServer(root) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("index.html"))
    }
}
