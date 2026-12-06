package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files

class LocalWebPreviewServerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun servesWebsiteFilesOnlyOnLoopbackAndStopsCleanly() {
        val root = temporaryFolder.newFolder("site")
        root.resolve("index.html").writeText("<!doctype html><title>Oreshnik Preview</title>")
        root.resolve("app.css").writeText("body{margin:0}")
        root.resolve(".env").writeText("API_KEY=must-not-be-served")
        root.resolve("app+modern.js").writeText("window.previewReady=true")
        val hiddenDirectory = root.resolve(".privatefolder").apply { mkdirs() }
        hiddenDirectory.resolve("config.json").writeText("{\"secret\":true}")
        Files.createSymbolicLink(root.toPath().resolve("hidden-alias"), hiddenDirectory.toPath())
        val outside = temporaryFolder.root.resolve("outside.txt").apply { writeText("outside-root") }
        val server = LocalWebPreviewServer(root, 0)

        try {
            val port = server.start()
            val previewUrl = server.url
            assertTrue(server.isRunning)
            assertTrue(previewUrl.startsWith("http://127.0.0.1:"))

            val bareRoot = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
            bareRoot.connectTimeout = 3000
            bareRoot.readTimeout = 3000
            assertEquals(404, bareRoot.responseCode)
            bareRoot.disconnect()

            val page = URL(previewUrl).openConnection() as HttpURLConnection
            page.connectTimeout = 3000
            page.readTimeout = 3000
            assertEquals(200, page.responseCode)
            assertTrue(page.getHeaderField("Content-Type").startsWith("text/html"))
            assertTrue(page.inputStream.bufferedReader().use { it.readText() }.contains("Oreshnik Preview"))
            val cookie = page.getHeaderField("Set-Cookie").orEmpty().substringBefore(';')
            page.disconnect()

            val rootRelativeAsset = URL("http://127.0.0.1:$port/app.css").openConnection() as HttpURLConnection
            rootRelativeAsset.setRequestProperty("Cookie", cookie)
            rootRelativeAsset.connectTimeout = 3000
            rootRelativeAsset.readTimeout = 3000
            assertEquals(200, rootRelativeAsset.responseCode)
            rootRelativeAsset.disconnect()

            val asset = URL(previewUrl + "app.css").openConnection() as HttpURLConnection
            asset.connectTimeout = 3000
            asset.readTimeout = 3000
            assertEquals(200, asset.responseCode)
            assertTrue(asset.inputStream.bufferedReader().use { it.readText() }.contains("margin:0"))
            asset.disconnect()

            val missingAsset = URL(previewUrl + "missing.js").openConnection() as HttpURLConnection
            missingAsset.connectTimeout = 3000
            missingAsset.readTimeout = 3000
            assertEquals(404, missingAsset.responseCode)
            missingAsset.disconnect()

            val spaRoute = URL(previewUrl + "settings/account").openConnection() as HttpURLConnection
            spaRoute.connectTimeout = 3000
            spaRoute.readTimeout = 3000
            assertEquals(200, spaRoute.responseCode)
            assertTrue(spaRoute.inputStream.bufferedReader().use { it.readText() }.contains("Oreshnik Preview"))
            spaRoute.disconnect()

            val secret = URL(previewUrl + ".env").openConnection() as HttpURLConnection
            secret.connectTimeout = 3000
            secret.readTimeout = 3000
            assertEquals(404, secret.responseCode)
            secret.disconnect()

            val plusPath = URL(previewUrl + "app%2Bmodern.js").openConnection() as HttpURLConnection
            plusPath.connectTimeout = 3000
            plusPath.readTimeout = 3000
            assertEquals(200, plusPath.responseCode)
            assertTrue(plusPath.inputStream.bufferedReader().use { it.readText() }.contains("previewReady"))
            plusPath.disconnect()

            val hiddenAlias = URL(previewUrl + "hidden-alias/config.json").openConnection() as HttpURLConnection
            hiddenAlias.connectTimeout = 3000
            hiddenAlias.readTimeout = 3000
            assertEquals(404, hiddenAlias.responseCode)
            hiddenAlias.disconnect()

            val traversal = URL(previewUrl + "%2e%2e/outside.txt").openConnection() as HttpURLConnection
            traversal.connectTimeout = 3000
            traversal.readTimeout = 3000
            // HttpURLConnection may normalize encoded dot segments before transmission.
            // Both a server-side traversal rejection (403) and a normalized missing-file response
            // (404) are safe; serving any content (200) is never acceptable.
            assertTrue(
                "Traversal must be rejected or resolve to a missing file, not served",
                traversal.responseCode == 403 || traversal.responseCode == 404
            )
            traversal.disconnect()
            assertTrue(outside.exists())

            val head = URL(previewUrl).openConnection() as HttpURLConnection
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
    fun canRestartWithAFreshCapabilityToken() {
        val root = temporaryFolder.newFolder("restartable-site")
        root.resolve("index.html").writeText("<title>Restartable</title>")
        val server = LocalWebPreviewServer(root, 0)
        try {
            server.start()
            val firstUrl = server.url
            server.close()
            assertFalse(server.isRunning)
            server.start()
            val secondUrl = server.url
            assertTrue(firstUrl != secondUrl)

            val newUrl = URL(secondUrl).openConnection() as HttpURLConnection
            newUrl.connectTimeout = 3000
            newUrl.readTimeout = 3000
            assertEquals(200, newUrl.responseCode)
            newUrl.disconnect()
        } finally {
            server.close()
        }
    }

    @Test
    fun fallsBackToEphemeralLoopbackPortWhenRequestedPortIsBusy() {
        val root = temporaryFolder.newFolder("busy-port-site")
        root.resolve("index.html").writeText("<title>Fallback Preview</title>")
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { occupied ->
            val requestedPort = occupied.localPort
            val server = LocalWebPreviewServer(root, requestedPort)
            try {
                val actualPort = server.start()
                assertTrue(actualPort > 0)
                assertTrue(actualPort != requestedPort)
                assertTrue(server.didFallbackToEphemeralPort)
                assertTrue(server.isRunning)

                val page = URL(server.url).openConnection() as HttpURLConnection
                page.connectTimeout = 3000
                page.readTimeout = 3000
                assertEquals(200, page.responseCode)
                assertTrue(page.inputStream.bufferedReader().use { it.readText() }.contains("Fallback Preview"))
                page.disconnect()
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun requiresAnIndexHtmlEntryPoint() {
        val root = temporaryFolder.newFolder("empty-site")
        root.resolve("readme.txt").writeText("not a web root")
        val error = runCatching { LocalWebPreviewServer(root) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("index.html"))
    }
}
