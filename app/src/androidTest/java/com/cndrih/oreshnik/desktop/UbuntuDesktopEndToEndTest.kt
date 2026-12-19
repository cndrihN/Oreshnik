package com.cndrih.oreshnik.desktop

import android.app.Instrumentation
import android.content.ClipboardManager
import android.os.SystemClock
import android.widget.TextView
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
import com.cndrih.oreshnik.tools.AndroidSdkManager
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
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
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
        assertTrue("The complete XAPK must include the Ubuntu ARM64 rootfs payload.", ubuntu.isBundledPayloadPresent())
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu ARM64 userspace did not become ready.", ubuntu.isInstalled())
        val sdk = AndroidSdkManager(context).installOrUpdate()
        assertTrue("Ubuntu Android SDK/NDK component did not verify: ${sdk.message}", sdk.installed)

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

                // Probe only websockify for readiness. Bare TCP connections to 5901
                // are unauthenticated RFB attempts and can trip TigerVNC's IP blacklist
                // before the authenticated handshake below gets a chance to run.
                val gatewayReady = waitUntil(75_000L) {
                    canConnect(6080, 250)
                }
                if (!gatewayReady) {
                    val log = java.io.File(ubuntu.persistentLogDirectory, "desktop-session.log")
                    throw AssertionError(
                        "Ubuntu desktop did not bring up the noVNC gateway on port 6080. desktop-session.log: " +
                            log.takeIf { it.isFile }?.readText()?.takeLast(5000).orEmpty()
                    )
                }

                val passwdFile = java.io.File(ubuntu.rootfs, "root/.config/tigervnc/passwd")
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

                // vnc.html loads these same-origin assets before noVNC removes its loading marker.
                for (asset in listOf("defaults.json", "mandatory.json", "app/ui.js", "app/error-handler.js")) {
                    val response = fetchHttpPage("http://127.0.0.1:6080/$asset")
                    assertTrue(
                        "Websockify did not serve the noVNC asset $asset (HTTP ${response.first}).",
                        response.first == 200 && response.second.isNotBlank()
                    )
                }

                val vncPassword = context.getSharedPreferences(
                    "ubuntu_desktop_credentials", android.content.Context.MODE_PRIVATE
                ).getString("vnc_password", null)
                assertFalse("The app did not persist the VNC password for the in-app desktop viewer.",
                    vncPassword.isNullOrBlank())

                val rfb = authenticateRfb(5901, vncPassword!!)
                assertTrue("TigerVNC did not negotiate a current RFB protocol: ${rfb.version}",
                    rfb.version.startsWith("RFB 003."))
                assertEquals("TigerVNC desktop width is unexpected.", 1280, rfb.width)
                assertEquals("TigerVNC desktop height is unexpected.", 720, rfb.height)
                assertTrue("TigerVNC did not serve a framebuffer update.", rfb.updateRectangles > 0)
                assertTrue("TigerVNC returned no framebuffer pixel payload.", rfb.firstRectanglePixelBytes > 0)

                val credentialHint = AtomicReference<TextView?>()
                instrumentation.runOnMainSync {
                    credentialHint.set(findTextViewContaining(desktopActivity!!.window.decorView, "VNC password:"))
                }
                assertNotNull("The in-app desktop did not expose its user VNC password/copy hint.", credentialHint.get())
                val clipboardManager = desktopActivity!!.getSystemService(ClipboardManager::class.java)
                assertNotNull("The desktop activity has no ClipboardManager.", clipboardManager)
                val clipboard = clipboardManager!!

                // Android restricts clipboard read-back to a foreground/focused app on
                // modern releases. Confirm the real desktop Activity owns window focus
                // before tapping the hint and again immediately before reading the clip.
                val desktopHasFocus = waitUntil(5_000L) {
                    var focused = false
                    instrumentation.runOnMainSync {
                        val activity = desktopActivity!!
                        focused = !activity.isFinishing && !activity.isDestroyed &&
                            activity.hasWindowFocus() && activity.window.decorView.isShown
                    }
                    focused
                }
                assertTrue(
                    "Ubuntu desktop Activity is not foregrounded; clipboard access would be restricted.",
                    desktopHasFocus
                )

                val clipboardChanged = CountDownLatch(1)
                val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
                    clipboardChanged.countDown()
                }
                clipboard.addPrimaryClipChangedListener(clipboardListener)
                try {
                    val hintVisible = AtomicReference(false)
                    val hintClickable = AtomicReference(false)
                    val clickAccepted = AtomicReference(false)
                    instrumentation.runOnMainSync {
                        val hint = credentialHint.get()!!
                        hintVisible.set(hint.isShown)
                        hintClickable.set(hint.isEnabled && hint.isClickable && hint.hasOnClickListeners())
                        clickAccepted.set(hint.performClick())
                    }
                    assertTrue("The VNC password hint is not visible.", hintVisible.get())
                    assertTrue("The VNC password hint is not enabled/clickable.", hintClickable.get())
                    assertTrue("The VNC password hint click was not handled.", clickAccepted.get())
                    assertTrue("Tapping the VNC password hint did not update the system clipboard.",
                        clipboardChanged.await(5, TimeUnit.SECONDS))

                    val desktopStillHasFocus = waitUntil(3_000L) {
                        var focused = false
                        instrumentation.runOnMainSync {
                            val activity = desktopActivity!!
                            focused = !activity.isFinishing && !activity.isDestroyed &&
                                activity.hasWindowFocus() && activity.window.decorView.isShown
                        }
                        focused
                    }
                    assertTrue(
                        "Ubuntu desktop lost foreground/window focus before clipboard read-back.",
                        desktopStillHasFocus
                    )

                    val copiedPassword = AtomicReference<String?>()
                    instrumentation.runOnMainSync {
                        // Read from the focused desktop Activity's context on its UI thread.
                        copiedPassword.set(
                            clipboard.primaryClip?.getItemAt(0)?.coerceToText(desktopActivity!!)?.toString()
                        )
                    }
                    assertEquals("Tapping the desktop VNC password hint did not copy the password.",
                        vncPassword, copiedPassword.get())
                } finally {
                    clipboard.removePrimaryClipChangedListener(clipboardListener)
                }

                val websocketStatus = websocketHandshake(6080)
                assertTrue("noVNC WebSocket did not upgrade successfully: $websocketStatus",
                    websocketStatus.startsWith("HTTP/1.1 101") ||
                        websocketStatus.startsWith("HTTP/1.0 101"))

                val webViewRef = AtomicReference<WebView?>()
                val webViewUrl = AtomicReference<String?>()
                val urlReady = waitUntil(20_000L) {
                    // WebView APIs, including getUrl(), must be accessed on its owning UI thread.
                    instrumentation.runOnMainSync {
                        val webView = findWebView(desktopActivity!!.window.decorView)
                        webViewRef.set(webView)
                        webViewUrl.set(webView?.url)
                    }
                    webViewUrl.get()?.contains("/vnc.html") == true
                }
                assertTrue(
                    "The in-app WebView did not navigate to the local noVNC viewer. " +
                        "Last observed URL=" + (webViewUrl.get() ?: "<none>"),
                    urlReady
                )

                // A URL is available before noVNC's module script has finished UI.start().
                // Poll the real noVNC initialization marker instead of sampling readyState once.
                val pageState = AtomicReference<String?>()
                val viewerInitialized = waitUntil(30_000L) {
                    val jsDone = CountDownLatch(1)
                    instrumentation.runOnMainSync {
                        val webView = webViewRef.get()
                        if (webView == null) {
                            pageState.set("<WebView unavailable>")
                            jsDone.countDown()
                        } else {
                            webView.evaluateJavascript(
                                """
                                (function () {
                                    const root = document.documentElement;
                                    return {
                                    ready: document.readyState,
                                    title: document.title,
                                    body: !!document.body,
                                    noVNCLoading: !!root && root.classList.contains('noVNC_loading'),
                                    noVNCContainer: !!document.getElementById('noVNC_container'),
                                    connectButton: !!document.getElementById('noVNC_connect_button'),
                                    controlBar: !!document.getElementById('noVNC_control_bar')
                                };
                                })()
                                """.trimIndent()
                            ) { value ->
                                pageState.set(value)
                                jsDone.countDown()
                            }
                        }
                    }
                    val callbackCompleted = jsDone.await(2, TimeUnit.SECONDS)
                    val state = pageState.get().orEmpty()
                    callbackCompleted &&
                        state.contains("\"title\":\"noVNC\"") &&
                        state.contains("\"body\":true") &&
                        state.contains("\"noVNCLoading\":false") &&
                        state.contains("\"noVNCContainer\":true") &&
                        state.contains("\"connectButton\":true") &&
                        state.contains("\"controlBar\":true")
                }
                assertTrue(
                    "The in-app noVNC UI did not finish initialization within 30 seconds. " +
                        "Last JavaScript state=" + (pageState.get() ?: "<none>"),
                    viewerInitialized
                )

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
                    "xwininfo", "xdpyinfo", "xprop", "xset", "fc-match"
                )
                val missing = requiredCommands - inventory
                assertTrue("Ubuntu command inventory is missing desktop components: $missing", missing.isEmpty())

                val sessionCheck = runWorkspace(commandTool, """
                    set -eu
                    export DISPLAY=:1
                    test -S /tmp/.X11-unix/X1
                    test -d /dev/pts
                    test -c /dev/pts/ptmx
                    test -d /dev/shm
                    test -r /dev/random

                    # This service and the workspace command use separate PRoot process views.
                    # Verify the service's own XFCE startup checks via its atomic readiness marker.
                    READY_FILE=/tmp/oreshnik-xfce-session-ready
                    test -s "${'$'}READY_FILE" || { echo "XFCE service readiness marker is missing"; exit 31; }
                    grep -Fxq 'display=:1' "${'$'}READY_FILE"
                    for component in Xtigervnc xfce4-session xfce4-panel xfdesktop xfwm4; do
                      grep -Eq "^${'$'}component=[1-9][0-9]*${'$'}" "${'$'}READY_FILE" || {
                        echo "XFCE service did not record a live ${'$'}component process"
                        cat "${'$'}READY_FILE"
                        exit 31
                      }
                    done

                    # Independently confirm that X11 is responsive, xfwm4 is the active
                    # EWMH window manager, and the XFCE panel exposes a dock window.
                    xdpyinfo -display :1 >/tmp/oreshnik-xdpyinfo.txt
                    WM_CHECK="${'$'}(xprop -display :1 -root _NET_SUPPORTING_WM_CHECK 2>&1)"
                    WM_ID="${'$'}(printf '%s\n' "${'$'}WM_CHECK" | sed -n 's/.*window id # \(0x[[:xdigit:]]*\).*/\1/p')"
                    test -n "${'$'}WM_ID" || { echo "X11 has no EWMH window manager: ${'$'}WM_CHECK"; exit 33; }
                    WM_NAME="${'$'}(xprop -display :1 -id "${'$'}WM_ID" _NET_WM_NAME 2>&1)"
                    printf '%s\n' "${'$'}WM_NAME"
                    printf '%s\n' "${'$'}WM_NAME" | grep -qi 'xfwm4' || {
                      echo "The active X11 window manager is not xfwm4"
                      exit 33
                    }

                    CLIENTS="${'$'}(xprop -display :1 -root _NET_CLIENT_LIST 2>&1)"
                    PANEL_FOUND=0
                    for WINDOW_ID in ${'$'}(printf '%s\n' "${'$'}CLIENTS" | grep -oE '0x[[:xdigit:]]+' || true); do
                      WINDOW_TYPE="${'$'}(xprop -display :1 -id "${'$'}WINDOW_ID" _NET_WM_WINDOW_TYPE 2>/dev/null || true)"
                      if printf '%s\n' "${'$'}WINDOW_TYPE" | grep -q '_NET_WM_WINDOW_TYPE_DOCK'; then
                        PANEL_FOUND=1
                        break
                      fi
                    done
                    test "${'$'}PANEL_FOUND" -eq 1 || {
                      echo "No live EWMH dock/panel window was found on the XFCE display"
                      xwininfo -display :1 -root -tree
                      exit 34
                    }
                    fc-match sans
                    echo XFCE_SESSION_PANEL_WM_AND_X11_DISPLAY_OK
                """.trimIndent())
                assertTrue("XFCE session or X11 display is not healthy: " + sessionCheck.take(5000),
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

                val commonDesktopApps = runWorkspace(commandTool, """
                    set -eu
                    export DISPLAY=:1
                    export XAUTHORITY=/root/.Xauthority
                    mkdir -p /tmp/oreshnik-desktop-apps
                    printf 'Desktop archive fixture\n' > /tmp/oreshnik-desktop-apps/readme.txt
                    zip -q /tmp/oreshnik-desktop-apps/fixture.zip /tmp/oreshnik-desktop-apps/readme.txt
                    ffmpeg -hide_banner -loglevel error -y -f lavfi -i color=c=orange:s=96x64 -frames:v 1 /tmp/oreshnik-desktop-apps/fixture.png
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=:1
                      export XAUTHORITY=/root/.Xauthority
                      xfce4-settings-manager >/tmp/oreshnik-desktop-apps/settings.log 2>&1 &
                      xfce4-appfinder >/tmp/oreshnik-desktop-apps/appfinder.log 2>&1 &
                      xfce4-taskmanager >/tmp/oreshnik-desktop-apps/taskmanager.log 2>&1 &
                      galculator >/tmp/oreshnik-desktop-apps/galculator.log 2>&1 &
                      xarchiver /tmp/oreshnik-desktop-apps/fixture.zip >/tmp/oreshnik-desktop-apps/xarchiver.log 2>&1 &
                      ristretto /tmp/oreshnik-desktop-apps/fixture.png >/tmp/oreshnik-desktop-apps/ristretto.log 2>&1 &
                      sleep 5
                      pgrep -f '[x]fce4-settings-manager' >/dev/null || { echo GUI_APPLICATION_FAILED=xfce4-settings-manager; cat /tmp/oreshnik-desktop-apps/settings.log; exit 51; }
                      pgrep -f '[x]fce4-appfinder' >/dev/null || { echo GUI_APPLICATION_FAILED=xfce4-appfinder; cat /tmp/oreshnik-desktop-apps/appfinder.log; exit 51; }
                      pgrep -f '[x]fce4-taskmanager' >/dev/null || { echo GUI_APPLICATION_FAILED=xfce4-taskmanager; cat /tmp/oreshnik-desktop-apps/taskmanager.log; exit 51; }
                      pgrep -f '[g]alculator' >/dev/null || { echo GUI_APPLICATION_FAILED=galculator; cat /tmp/oreshnik-desktop-apps/galculator.log; exit 51; }
                      pgrep -f '[x]archiver' >/dev/null || { echo GUI_APPLICATION_FAILED=xarchiver; cat /tmp/oreshnik-desktop-apps/xarchiver.log; exit 51; }
                      pgrep -f '[r]istretto' >/dev/null || { echo GUI_APPLICATION_FAILED=ristretto; cat /tmp/oreshnik-desktop-apps/ristretto.log; exit 51; }
                      xwininfo -display :1 -root -tree > /tmp/oreshnik-desktop-apps/windows.txt
                      xfce4-screenshooter --fullscreen --save /tmp/oreshnik-desktop-apps/desktop.png >/tmp/oreshnik-desktop-apps/screenshooter.log 2>&1
                      test -s /tmp/oreshnik-desktop-apps/desktop.png
                      head -c 8 /tmp/oreshnik-desktop-apps/desktop.png | od -An -tx1 | grep -qi '89 50 4e 47 0d 0a 1a 0a'
                      echo XFCE_SETTINGS_APPFINDER_TASKMANAGER_CALCULATOR_ARCHIVER_IMAGE_VIEWER_AND_SCREENSHOT_OK
                      cat /tmp/oreshnik-desktop-apps/windows.txt
                    '
                """.trimIndent(), timeoutSeconds = 60)
                assertTrue("One or more XFCE desktop applications or the screenshot utility failed: " +
                    commonDesktopApps.take(6500),
                    commonDesktopApps.contains("XFCE_SETTINGS_APPFINDER_TASKMANAGER_CALCULATOR_ARCHIVER_IMAGE_VIEWER_AND_SCREENSHOT_OK"))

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
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            status to (stream?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally {
            connection.disconnect()
        }
    }

    private data class RfbHandshake(
        val version: String,
        val width: Int,
        val height: Int,
        val updateRectangles: Int,
        val firstRectanglePixelBytes: Int
    )

    /** Complete VNCAuth plus one full framebuffer update; this is a real authenticated VNC session. */
    private fun authenticateRfb(port: Int, password: String): RfbHandshake {
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            val versionBytes = ByteArray(12)
            input.readFully(versionBytes)
            val version = String(versionBytes, Charsets.US_ASCII)
            require(version.startsWith("RFB 003.")) { "Unexpected VNC protocol banner: $version" }
            output.write(versionBytes)
            output.flush()

            fun readFailureReason(): String {
                val length = input.readInt()
                require(length in 0..65_536) { "RFB server returned an invalid failure-reason length: $length" }
                val bytes = ByteArray(length)
                input.readFully(bytes)
                return String(bytes, Charsets.UTF_8)
            }

            val protocolMinor = version.substring(8, 11).toIntOrNull()
                ?: error("Invalid RFB protocol version: $version")
            if (protocolMinor <= 3) {
                // RFB 3.3 sends one 32-bit server-selected security type, not the
                // one-byte security-type count used by RFB 3.7 and 3.8.
                val selectedSecurityType = input.readInt()
                require(selectedSecurityType != 0) {
                    "TigerVNC rejected the connection before security negotiation (RFB $version): ${readFailureReason()}"
                }
                require(selectedSecurityType == 2) {
                    "TigerVNC selected unsupported RFB 3.3 security type $selectedSecurityType; VNCAuth (2) is required."
                }
            } else {
                val securityTypeCount = input.readUnsignedByte()
                require(securityTypeCount > 0) {
                    "TigerVNC offered no security types (RFB $version): ${readFailureReason()}"
                }
                val securityTypes = ByteArray(securityTypeCount)
                input.readFully(securityTypes)
                require(securityTypes.any { (it.toInt() and 0xff) == 2 }) {
                    "TigerVNC did not offer VNCAuth (RFB $version). Security types: ${securityTypes.joinToString()}"
                }
                output.writeByte(2) // VNCAuth selection is sent only in RFB 3.7+.
                output.flush()
            }

            val challenge = ByteArray(16)
            input.readFully(challenge)
            val key = ByteArray(8) { index ->
                val character = if (index < password.length) password[index].code else 0
                reverseBits(character.toByte())
            }
            val cipher = Cipher.getInstance("DES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
            output.write(cipher.doFinal(challenge))
            output.flush()

            val securityResult = input.readInt()
            require(securityResult == 0) {
                "TigerVNC rejected the saved password (security result $securityResult)."
            }

            output.writeByte(1) // shared desktop
            output.flush()
            val width = input.readUnsignedShort()
            val height = input.readUnsignedShort()
            val pixelFormat = ByteArray(16)
            input.readFully(pixelFormat)
            val serverNameLength = input.readInt()
            require(serverNameLength in 0..65_536) { "Invalid VNC server name length: $serverNameLength" }
            val serverName = ByteArray(serverNameLength)
            input.readFully(serverName)
            require(width > 0 && height > 0) { "TigerVNC returned an empty framebuffer." }

            // Ask for raw encoding so the framebuffer update can be validated without decoding ZRLE/Hextile.
            output.writeByte(2) // SetEncodings
            output.writeByte(0)
            output.writeShort(1)
            output.writeInt(0) // Raw
            output.writeByte(3) // FramebufferUpdateRequest
            output.writeByte(0) // full (non-incremental) refresh
            output.writeShort(0)
            output.writeShort(0)
            output.writeShort(width)
            output.writeShort(height)
            output.flush()

            val serverMessageType = input.readUnsignedByte()
            require(serverMessageType == 0) {
                "Expected an RFB FramebufferUpdate (message 0), received $serverMessageType."
            }
            input.readUnsignedByte() // padding
            val rectangles = input.readUnsignedShort()
            require(rectangles > 0) { "TigerVNC returned an empty framebuffer update." }
            val x = input.readUnsignedShort()
            val y = input.readUnsignedShort()
            val rectangleWidth = input.readUnsignedShort()
            val rectangleHeight = input.readUnsignedShort()
            val encoding = input.readInt()
            require(encoding == 0 && rectangleWidth > 0 && rectangleHeight > 0) {
                "TigerVNC's first framebuffer rectangle is not a non-empty Raw rectangle: " +
                    "x=$x y=$y width=$rectangleWidth height=$rectangleHeight encoding=$encoding"
            }
            val bytesPerPixel = (pixelFormat[0].toInt() and 0xff) / 8
            require(bytesPerPixel in 1..4) { "TigerVNC reported an invalid pixel depth." }
            val payloadLength = rectangleWidth.toLong() * rectangleHeight.toLong() * bytesPerPixel
            require(payloadLength in 1..(32L * 1024L * 1024L)) {
                "TigerVNC framebuffer rectangle has an unsafe payload length: $payloadLength"
            }
            val pixelPayload = ByteArray(payloadLength.toInt())
            input.readFully(pixelPayload)
            RfbHandshake(version, width, height, rectangles, pixelPayload.size)
        }
    }

    private fun reverseBits(value: Byte): Byte {
        var source = value.toInt() and 0xff
        var reversed = 0
        repeat(8) {
            reversed = (reversed shl 1) or (source and 1)
            source = source ushr 1
        }
        return reversed.toByte()
    }

    private fun findTextViewContaining(root: View, expected: String): TextView? {
        if (root is TextView && root.text?.toString()?.contains(expected, ignoreCase = true) == true) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findTextViewContaining(root.getChildAt(index), expected)?.let { return it }
            }
        }
        return null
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
