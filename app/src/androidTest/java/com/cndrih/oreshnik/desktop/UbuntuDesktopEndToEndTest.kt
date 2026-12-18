package com.cndrih.oreshnik.desktop

import android.app.Instrumentation
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.view.GravityCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.tools.ToolRequest
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceCommandTool
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class UbuntuDesktopEndToEndTest {
    @Test
    fun drawerOpensRealUbuntuXfceDesktopAndGuiApplicationsWorkThroughNoVnc() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue("The complete XAPK must have installed the Ubuntu ARM64 rootfs first.", ubuntu.isInstalled())

        val monitor = instrumentation.addMonitor(UbuntuDesktopActivity::class.java.name, null, false)
        var desktopActivity: UbuntuDesktopActivity? = null

        ActivityScenario.launch(MainActivity::class.java).use { mainScenario ->
            try {
                val shellReady = waitUntil(45_000L) {
                    var ready = false
                    mainScenario.onActivity { activity ->
                        ready = activity.appDrawer.isLaidOut &&
                            activity.drawerRows[R.id.nav_ubuntu_desktop] != null
                    }
                    ready
                }
                assertTrue("MainActivity did not expose its Ubuntu desktop drawer entry.", shellReady)

                mainScenario.onActivity { activity ->
                    activity.appDrawer.openDrawer(GravityCompat.START, false)
                    val desktopRow = activity.drawerRows[R.id.nav_ubuntu_desktop]
                    assertNotNull("Ubuntu desktop drawer item is missing.", desktopRow)
                    assertTrue("Ubuntu desktop drawer item did not accept a click.", desktopRow!!.performClick())
                }

                desktopActivity = instrumentation.waitForMonitorWithTimeout(monitor, 15_000L) as? UbuntuDesktopActivity
                assertNotNull("Selecting Ubuntu desktop did not open UbuntuDesktopActivity.", desktopActivity)
                instrumentation.waitForIdleSync()

                val gatewayReady = waitUntil(50_000L) {
                    canConnect(5901, 250) && canConnect(6080, 250)
                }
                if (!gatewayReady) {
                    val log = java.io.File(ubuntu.persistentLogDirectory, "desktop-session.log")
                    throw AssertionError(
                        "Ubuntu desktop did not bring up both TigerVNC :1 and noVNC :6080. desktop-session.log: " +
                            log.takeIf { it.isFile }?.readText()?.takeLast(5000).orEmpty()
                    )
                }

                val passwdFile = java.io.File(ubuntu.rootfs, "root/.vnc/passwd")
                assertTrue("TigerVNC did not create its VNC password file.", passwdFile.isFile && passwdFile.length() >= 8L)
                val passwdMode = runCatching {
                    java.nio.file.Files.getPosixFilePermissions(passwdFile.toPath())
                }.getOrNull()
                if (passwdMode != null) {
                    assertFalse("VNC password file must not be group-readable.",
                        passwdMode.contains(java.nio.file.attribute.PosixFilePermission.GROUP_READ))
                    assertFalse("VNC password file must not be world-readable.",
                        passwdMode.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ))
                }

                val page = fetchHttpPage("http://127.0.0.1:6080/vnc.html")
                assertTrue("noVNC page did not return HTTP 200.", page.first == 200)
                assertTrue("noVNC HTML page was not served by Ubuntu's websockify instance.",
                    page.second.contains("noVNC", ignoreCase = true) ||
                        page.second.contains("vnc.html", ignoreCase = true))

                val rfbBanner = readRfbBanner(5901)
                assertTrue("TigerVNC did not return a valid RFB protocol banner: $rfbBanner",
                    rfbBanner.startsWith("RFB 003."))

                val websocketStatus = websocketHandshake(6080)
                assertTrue("noVNC WebSocket did not upgrade successfully: $websocketStatus",
                    websocketStatus.startsWith("HTTP/1.1 101") ||
                        websocketStatus.startsWith("HTTP/1.0 101"))

                val webViewRef = AtomicReference<WebView?>()
                val urlReady = waitUntil(12_000L) {
                    instrumentation.runOnMainSync {
                        webViewRef.set(findWebView(desktopActivity!!.window.decorView))
                    }
                    webViewRef.get()?.url?.contains("/vnc.html") == true
                }
                assertTrue("The in-app WebView did not navigate to the local noVNC viewer.", urlReady)

                val jsResult = AtomicReference<String?>()
                val jsDone = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    webViewRef.get()!!.evaluateJavascript(
                        "JSON.stringify({ready:document.readyState,title:document.title,body:!!document.body})"
                    ) { value ->
                        jsResult.set(value)
                        jsDone.countDown()
                    }
                }
                assertTrue("The noVNC page JavaScript did not finish loading.",
                    jsDone.await(12, TimeUnit.SECONDS))
                val pageState = jsResult.get().orEmpty()
                assertTrue("The in-app noVNC document did not render: $pageState",
                    pageState.contains("complete") && pageState.contains("noVNC") && pageState.contains("body"))

                val access = WorkspaceFolderAccess(context)
                assertFalse("Desktop smoke test must use Oreshnik's private workspace, not an external folder.",
                    access.isExternalSelected)
                val commandTool = WorkspaceCommandTool(context, access)
                val inventory = commandTool.availableCommands().toSet()
                val requiredCommands = setOf(
                    "Xtigervnc", "tigervncserver", "vncpasswd", "websockify", "novnc_proxy",
                    "dbus-run-session", "startxfce4", "xfce4-session", "xfce4-panel",
                    "xfdesktop", "xfwm4", "xfce4-terminal", "thunar", "mousepad",
                    "xfce4-settings-manager", "xfce4-appfinder", "xfce4-screenshooter",
                    "xfce4-taskmanager", "xarchiver", "ristretto", "galculator",
                    "xwininfo", "xdpyinfo", "xset", "fc-match"
                )
                val missing = requiredCommands - inventory
                assertTrue("Ubuntu command inventory is missing desktop components: $missing", missing.isEmpty())

                val sessionCheck = runWorkspace(commandTool, """
                    set -eu
                    export DISPLAY=:1
                    export XAUTHORITY=/root/.Xauthority
                    test -S /tmp/.X11-unix/X1
                    pgrep -x xfce4-session >/dev/null || { echo "missing xfce4-session"; ps -ef; exit 31; }
                    pgrep -x xfce4-panel >/dev/null || { echo "missing xfce4-panel"; ps -ef; exit 31; }
                    pgrep -x xfdesktop >/dev/null || { echo "missing xfdesktop"; ps -ef; exit 31; }
                    pgrep -x xfwm4 >/dev/null || { echo "missing xfwm4"; ps -ef; exit 31; }
                    if ! pgrep -x Xtigervnc >/dev/null 2>&1 && ! pgrep -x Xvnc >/dev/null 2>&1; then
                      echo "TigerVNC X server process is not running"
                      ps -ef
                      exit 32
                    fi
                    xdpyinfo -display :1 >/tmp/oreshnik-xdpyinfo.txt
                    fc-match sans
                    echo XFCE_SESSION_PANEL_WM_AND_X11_DISPLAY_OK
                """.trimIndent())
                assertTrue("XFCE session or X11 display is not healthy: " + sessionCheck.take(3500),
                    sessionCheck.contains("XFCE_SESSION_PANEL_WM_AND_X11_DISPLAY_OK"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-desktop-smoke
                    printf 'Oreshnik desktop editor smoke test\n' > /tmp/oreshnik-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=:1
                      export XAUTHORITY=/root/.Xauthority
                      thunar /workspace >/tmp/oreshnik-desktop-smoke/thunar.log 2>&1 &
                      mousepad /tmp/oreshnik-desktop-smoke/editor-test.txt >/tmp/oreshnik-desktop-smoke/mousepad.log 2>&1 &
                      xfce4-terminal --disable-server --title="Oreshnik Desktop Smoke" --command="sh -c \"printf TERMINAL_WINDOW_OK > /tmp/oreshnik-desktop-smoke/terminal-marker; sleep 12\"" >/tmp/oreshnik-desktop-smoke/terminal.log 2>&1 &
                      cleanup() {
                        pkill -x thunar 2>/dev/null || true
                        pkill -x mousepad 2>/dev/null || true
                        pkill -x xfce4-terminal 2>/dev/null || true
                      }
                      trap cleanup EXIT
                      sleep 3
                      xwininfo -display :1 -root -tree > /tmp/oreshnik-desktop-smoke/windows.txt
                      test -s /tmp/oreshnik-desktop-smoke/terminal-marker
                      grep -Eqi "File Manager|Thunar" /tmp/oreshnik-desktop-smoke/windows.txt
                      grep -qi "Mousepad" /tmp/oreshnik-desktop-smoke/windows.txt
                      grep -qi "Oreshnik Desktop Smoke" /tmp/oreshnik-desktop-smoke/windows.txt
                      echo THUNAR_MOUSEPAD_AND_XFCE_TERMINAL_WINDOWS_OPENED
                      cat /tmp/oreshnik-desktop-smoke/windows.txt
                    '
                """.trimIndent(), timeoutSeconds = 45)
                assertTrue("The XFCE file manager, text editor or terminal did not create desktop windows: " +
                    guiAppsCheck.take(5000),
                    guiAppsCheck.contains("THUNAR_MOUSEPAD_AND_XFCE_TERMINAL_WINDOWS_OPENED"))

                // PRoot shares Android's kernel and does not provide systemd or privileged mounts.
                val boundary = runWorkspace(commandTool, """
                    set -eu
                    /usr/local/bin/oreshnik-service-status >/tmp/oreshnik-service-status.out 2>&1 || true
                    grep -q "systemd services are not managed inside Oreshnik PRoot userspace" /tmp/oreshnik-service-status.out
                    echo PRoot_SYSTEMD_BOUNDARY_CONFIRMED
                """.trimIndent())
                assertTrue("PRoot/systemd capability boundary is not reported correctly: " + boundary,
                    boundary.contains("PRoot_SYSTEMD_BOUNDARY_CONFIRMED"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching { instrumentation.runOnMainSync { activity.finish() } }
                }
                UbuntuDesktopService.stop(context)
                val stopped = waitUntil(12_000L) { !canConnect(6080, 200) && !canConnect(5901, 200) }
                assertTrue("Ubuntu desktop did not release its VNC/noVNC ports after Stop.", stopped)
                instrumentation.removeMonitor(monitor)
            }
        }
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60
    ): String {
        val result = commandTool.execute(
            ToolRequest(
                arguments = mapOf(
                    "action" to "run",
                    "project" to ".",
                    "command" to "sh",
                    "args" to JSONArray(listOf("-c", script)).toString(),
                    "timeout_seconds" to timeoutSeconds.toString()
                )
            )
        )
        assertTrue("Ubuntu workspace command failed: " + result.output.take(2500),
            result.success && result.output.contains("Exit code: 0"))
        return result.output
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            SystemClock.sleep(200L)
        }
        return runCatching { condition() }.getOrDefault(false)
    }

    private fun canConnect(port: Int, timeoutMs: Int): Boolean = runCatching {
        Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), timeoutMs) }
        true
    }.getOrDefault(false)

    private fun fetchHttpPage(address: String): Pair<Int, String> {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = 4_000
        connection.readTimeout = 6_000
        connection.instanceFollowRedirects = false
        return try {
            connection.connect()
            connection.responseCode to connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun readRfbBanner(port: Int): String {
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val bytes = ByteArray(12)
            DataInputStream(socket.getInputStream()).readFully(bytes)
            String(bytes, Charsets.US_ASCII)
        }
    }

    private fun websocketHandshake(port: Int): String {
        val keyBytes = ByteArray(16).also(SecureRandom()::nextBytes)
        val key = Base64.getEncoder().encodeToString(keyBytes)
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 6_000
            val request = buildString {
                append("GET /websockify HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: $key\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("Origin: http://127.0.0.1:$port\r\n\r\n")
            }
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val input = DataInputStream(socket.getInputStream())
            val header = ByteArrayOutputStream()
            var matched = 0
            val terminator = byteArrayOf(13, 10, 13, 10)
            while (header.size() < 16_384) {
                val next = input.read()
                if (next < 0) break
                header.write(next)
                matched = when {
                    next == terminator[matched].toInt() -> matched + 1
                    next == terminator[0].toInt() -> 1
                    else -> 0
                }
                if (matched == terminator.size) break
            }
            header.toString(Charsets.US_ASCII.name())
        }
    }

    private fun findWebView(root: View): WebView? {
        if (root is WebView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findWebView(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
