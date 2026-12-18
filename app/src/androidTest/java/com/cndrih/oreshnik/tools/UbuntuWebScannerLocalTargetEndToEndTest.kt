package com.cndrih.oreshnik.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exercises Ubuntu web scanners only against a short-lived, in-process HTTP fixture bound to
 * 127.0.0.1. Oreshnik's normal security-scope guard remains enabled; this test temporarily
 * authorizes only loopback and restores the user's previous setting after completion.
 */
@RunWith(AndroidJUnit4::class)
class UbuntuWebScannerLocalTargetEndToEndTest {
    @Test
    fun ubuntuScannersProbeOnlyTheAuthorizedLocalHttpFixture() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue("The XAPK must include the Ubuntu ARM64 userspace.", ubuntu.isBundledPayloadPresent())
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu did not become ready.", ubuntu.isInstalled())

        val access = WorkspaceFolderAccess(context)
        assertTrue("Scanner regression tests must use the private Oreshnik workspace.", !access.isExternalSelected)
        val project = File(access.root, ".oreshnik-web-scanner-smoke-" + System.nanoTime()).apply { mkdirs() }
        val settings = context.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
        val hadPreviousScope = settings.contains("security_scope_hosts")
        val previousScope = settings.getString("security_scope_hosts", null)
        val fixture = LocalHttpFixture()

        try {
            settings.edit().putString("security_scope_hosts", "127.0.0.1").commit()
            File(project, "scanner-words.txt").writeText("admin\nrobots.txt\noreshnik-health\n")
            File(project, "scanner-local.yaml").writeText(
                """
                id: oreshnik-local-health-fixture
                info:
                  name: Oreshnik Local Health Fixture
                  author: oreshnik-ci
                  severity: info
                http:
                  - method: GET
                    path:
                      - "{{BaseURL}}/oreshnik-health"
                    matchers:
                      - type: word
                        part: body
                        words:
                          - ORESHNIK_LOCAL_SCAN_OK
                """.trimIndent() + "\n"
            )

            val base = fixture.baseUrl
            val scannerCases = listOf(
                ScannerCase("httpx", listOf("-u", base, "-status-code", "-title", "-silent", "-no-color")),
                ScannerCase("gobuster", listOf("dir", "-u", base, "-w", "scanner-words.txt", "-t", "2", "-q", "--timeout", "3s")),
                ScannerCase("ffuf", listOf("-u", "$base/FUZZ", "-w", "scanner-words.txt", "-mc", "200", "-s", "-noninteractive")),
                ScannerCase("dirsearch", listOf("-u", base, "-w", "scanner-words.txt", "--format", "simple", "--timeout", "3", "--retries", "0", "--max-rate", "3"), 90),
                ScannerCase("nuclei", listOf("-u", base, "-t", "scanner-local.yaml", "-duc", "-silent", "-no-color", "-timeout", "3", "-retries", "0", "-rate-limit", "3"), 90),
                ScannerCase("nikto", listOf("-h", base, "-nointeractive", "-maxtime", "20"), 45),
                ScannerCase("wafw00f", listOf(base), 45),
                ScannerCase("sqlmap", listOf("-u", "$base/?id=1", "--batch", "--smart", "--technique", "B", "--level", "1", "--risk", "1", "--timeout", "2", "--retries", "0", "--threads", "1", "--flush-session", "--output-dir", "sqlmap-output"), 90),
                ScannerCase("commix", listOf("--url", "$base/?cmd=hello", "--batch", "--time-limit", "12", "--level", "1", "--technique", "R", "--skip-heuristics", "--flush-session", "--output-dir", "commix-output"), 45),
                ScannerCase("xsstrike", listOf("-u", "$base/?search=hello", "--skip", "--timeout=3"), 45)
            )

            val tool = WorkspaceCommandTool(context, access)
            val results = mutableListOf<String>()
            for (scanner in scannerCases) {
                val requestsBefore = fixture.requestCount.get()
                val result = tool.execute(
                    ToolRequest(
                        arguments = mapOf(
                            "action" to "run",
                            "project" to project.name,
                            "command" to scanner.command,
                            "args" to JSONArray(scanner.args).toString(),
                            "timeout_seconds" to scanner.timeoutSeconds.toString()
                        )
                    )
                )
                val requestDelta = fixture.requestCount.get() - requestsBefore
                val exitCode = result.output.lineSequence()
                    .firstOrNull { it.startsWith("Exit code: ") }
                    ?.substringAfter("Exit code: ")
                    ?.trim()
                    ?.toIntOrNull()
                val commixCompletedWithoutFinding = scanner.command == "commix" &&
                    exitCode == 2 &&
                    result.output.contains("Automated All-in-One OS Command Injection Exploitation Tool")
                // Commix documents exit code 2 as a completed scan with no injectable parameter found.
                // Keep its non-zero ToolResult status honest while treating that result as a valid test outcome.
                val completedNormally = (result.success && exitCode == 0) || commixCompletedWithoutFinding
                results += scanner.command + ": " +
                    if (completedNormally && requestDelta > 0) {
                        if (commixCompletedWithoutFinding) "PASS (completed; no injection found; $requestDelta local HTTP requests)"
                        else "PASS ($requestDelta local HTTP requests)"
                    } else "FAIL exitOrRequestCheck exit=$exitCode requests=$requestDelta " + result.output.take(1000)
                assertTrue(
                    "${scanner.command} did not complete and send HTTP requests to the authorized local fixture. Results so far:\n" +
                        results.joinToString("\n"),
                    completedNormally && requestDelta > 0
                )
                if (scanner.command == "nuclei") {
                    assertTrue(
                        "Nuclei did not match the explicit local health template.",
                        result.output.contains("oreshnik-local-health-fixture")
                    )
                }
            }

            assertTrue(
                "The scanners did not make HTTP requests to the local fixture.\n" + results.joinToString("\n"),
                fixture.requestCount.get() > 0
            )
        } finally {
            fixture.close()
            if (hadPreviousScope) settings.edit().putString("security_scope_hosts", previousScope).commit()
            else settings.edit().remove("security_scope_hosts").commit()
            project.deleteRecursively()
        }
    }

    private data class ScannerCase(
        val command: String,
        val args: List<String>,
        val timeoutSeconds: Long = 60
    )

    private class LocalHttpFixture : Closeable {
        private val running = AtomicBoolean(true)
        val requestCount = AtomicInteger(0)
        private val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val workers = Executors.newCachedThreadPool()
        val baseUrl = "http://127.0.0.1:${server.localPort}"
        private val acceptThread = Thread {
            while (running.get()) {
                try {
                    val client = server.accept()
                    workers.submit { respond(client) }
                } catch (_: Exception) {
                    if (running.get()) requestCount.incrementAndGet()
                }
            }
        }.apply { name = "Oreshnik local scanner fixture"; isDaemon = true; start() }

        private fun respond(client: Socket) {
            client.use { socket ->
                socket.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                val requestLine = reader.readLine().orEmpty()
                if (requestLine.isBlank()) return
                while (true) {
                    val header = reader.readLine() ?: break
                    if (header.isEmpty()) break
                }
                requestCount.incrementAndGet()
                val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?').orEmpty()
                val (status, body) = when (path) {
                    "/", "/index.html" -> "200 OK" to
                        "<html><head><title>Oreshnik Local Scanner</title></head><body>ORESHNIK_LOCAL_SCAN_OK</body></html>"
                    "/admin" -> "200 OK" to "ORESHNIK_ADMIN_PATH"
                    "/robots.txt" -> "200 OK" to "User-agent: *\nDisallow: /private"
                    "/oreshnik-health" -> "200 OK" to "ORESHNIK_LOCAL_SCAN_OK"
                    else -> "404 Not Found" to "not found"
                }
                val bytes = body.toByteArray(StandardCharsets.UTF_8)
                val response = buildString {
                    append("HTTP/1.1 $status\r\n")
                    append("Server: Oreshnik-Local-Fixture\r\n")
                    append("Content-Type: text/html; charset=utf-8\r\n")
                    append("Content-Length: ${bytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(StandardCharsets.US_ASCII)
                socket.getOutputStream().apply { write(response); write(bytes); flush() }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            workers.shutdownNow()
            runCatching { acceptThread.join(2000L) }
        }
    }
}
