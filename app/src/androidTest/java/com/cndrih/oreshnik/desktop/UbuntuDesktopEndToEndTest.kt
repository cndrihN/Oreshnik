package com.cndrih.oreshnik.desktop

import android.app.Instrumentation
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.core.view.GravityCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import au.com.darkside.xserver.ScreenView
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.tools.AndroidSdkManager
import com.cndrih.oreshnik.tools.ToolRequest
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceCommandTool
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class UbuntuDesktopEndToEndTest {
    @Test
    fun drawerOpensNativeAndroidX11UbuntuDesktopAndGuiApplications() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue("The complete XAPK must include the Ubuntu ARM64 rootfs payload.", ubuntu.isBundledPayloadPresent())
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu ARM64 userspace did not become ready.", ubuntu.isInstalled())

        val sdk = AndroidSdkManager(context).installOrUpdate()
        assertTrue("Ubuntu Android SDK/NDK component did not verify: ${sdk.message}", sdk.installed)

        val monitor = instrumentation.addMonitor(NativeX11DesktopActivity::class.java.name, null, false)
        var desktopActivity: NativeX11DesktopActivity? = null
        val desktopLog = File(ubuntu.persistentLogDirectory, "desktop-session.log")
        // Never allow a stale READY marker from a previous attempt to satisfy this run.
        desktopLog.writeText("")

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

                desktopActivity = instrumentation.waitForMonitorWithTimeout(monitor, 15_000L)
                    as? NativeX11DesktopActivity
                assertNotNull("Selecting Ubuntu desktop did not open the native X11 Activity.", desktopActivity)
                instrumentation.waitForIdleSync()

                val nativeReady = waitUntil(90_000L) {
                    desktopLog.isFile && runCatching {
                        desktopLog.readText().contains("NATIVE_X11_XFCE_READY")
                    }.getOrDefault(false)
                }
                if (!nativeReady) {
                    throw AssertionError(
                        "Native X11/XFCE did not become ready. desktop-session.log: " +
                            desktopLog.takeIf { it.isFile }?.readText()?.takeLast(8000).orEmpty()
                    )
                }

                // Recreate the host Activity while XFCE is connected. The retained XServer,
                // port 6100 listener, X11 cookie and foreground service must survive it.
                val recreationMonitor = instrumentation.addMonitor(
                    NativeX11DesktopActivity::class.java.name, null, false
                )
                try {
                    instrumentation.runOnMainSync {
                        requireNotNull(desktopActivity).recreate()
                    }
                    val recreatedActivity = instrumentation.waitForMonitorWithTimeout(
                        recreationMonitor, 20_000L
                    ) as? NativeX11DesktopActivity
                    assertNotNull(
                        "Native desktop Activity recreation did not produce a replacement instance.",
                        recreatedActivity
                    )
                    desktopActivity = recreatedActivity
                    val retainedSession = waitUntil(15_000L) {
                        canConnect(NativeX11DesktopActivity.X11_PORT, 250) &&
                            UbuntuDesktopService.isSessionActive(context)
                    }
                    assertTrue(
                        "Activity recreation orphaned the embedded X11 listener or stopped XFCE.",
                        retainedSession
                    )
                } finally {
                    instrumentation.removeMonitor(recreationMonitor)
                }

                // XFCE can announce readiness and then abort. Snapshot its shell/session
                // diagnostics before the service receiver closes the Activity and X11 display.
                SystemClock.sleep(750L)
                val desktopLogAfterStartup = desktopLog.takeIf { it.isFile }
                    ?.let { runCatching { it.readText().takeLast(16000) }.getOrDefault("(unable to read desktop-session.log)") }
                    .orEmpty()
                val activityFinishing = AtomicReference(false)
                instrumentation.runOnMainSync {
                    activityFinishing.set(desktopActivity?.isFinishing == true)
                }
                assertFalse(
                    "The Ubuntu desktop service exited immediately after XFCE readiness. " +
                        "Captured desktop-session.log:\\n" + desktopLogAfterStartup,
                    activityFinishing.get()
                )

                val screenView = AtomicReference<ScreenView?>()
                var stableScreenWidth = 0
                var stableScreenHeight = 0
                var stableScreenSinceMs = 0L
                val screenVisible = waitUntil(20_000L) {
                    val sampleAtMs = SystemClock.elapsedRealtime()
                    instrumentation.runOnMainSync {
                        val view = findScreenView(desktopActivity!!.window.decorView)
                        screenView.set(view)
                        if (view != null && view.isShown && view.width > 0 &&
                            view.height > 0 && view.width >= view.height) {
                            if (view.width != stableScreenWidth || view.height != stableScreenHeight) {
                                stableScreenWidth = view.width
                                stableScreenHeight = view.height
                                stableScreenSinceMs = sampleAtMs
                            }
                        } else {
                            stableScreenWidth = 0
                            stableScreenHeight = 0
                            stableScreenSinceMs = 0L
                        }
                    }
                    val view = screenView.get()
                    view != null && view.isShown && view.width > 0 && view.height > 0 &&
                        view.width >= view.height && stableScreenSinceMs > 0L &&
                        sampleAtMs - stableScreenSinceMs >= 1_500L
                }
                assertTrue(
                    "The embedded native X11 ScreenView did not settle in a visible landscape surface. " +
                        "Observed geometry: ${screenView.get()?.width}x${screenView.get()?.height}; " +
                        "stable geometry: ${stableScreenWidth}x${stableScreenHeight}.",
                    screenVisible
                )

                val access = WorkspaceFolderAccess(context)
                assertFalse("Native desktop smoke test must use Oreshnik's private workspace.",
                    access.isExternalSelected)
                val commandTool = WorkspaceCommandTool(context, access)
                val inventory = commandTool.availableCommands().toSet()
                val requiredCommands = setOf(
                    "xdpyinfo", "xwininfo", "xprop", "dbus-run-session",
                    "xfce4-session", "xfce4-panel", "xfdesktop", "xfwm4",
                    "xfce4-terminal", "thunar", "mousepad"
                )
                val missing = requiredCommands - inventory
                assertTrue("Ubuntu command inventory is missing native desktop components: $missing",
                    missing.isEmpty())

                val x11Check = runWorkspace(commandTool, """
                    set -eu
                    test -s /root/.Xauthority
                    stat -c '%a' /root/.Xauthority | grep -qx 600
                    python3 - <<'PY'
                    import pathlib
                    import socket
                    import struct

                    data = pathlib.Path("/root/.Xauthority").read_bytes()
                    offset = 0
                    records = []
                    while offset < len(data):
                        family = struct.unpack_from(">H", data, offset)[0]
                        offset += 2
                        fields = []
                        for _ in range(4):
                            length = struct.unpack_from(">H", data, offset)[0]
                            offset += 2
                            fields.append(data[offset:offset + length])
                            offset += length
                        records.append((family, *fields))
                    assert len(records) == 2, f"Expected two Xauthority records, got {len(records)}"
                    internet, wildcard = records
                    assert internet[0] == 0, f"Expected FamilyInternet (0), got {internet[0]}"
                    assert internet[1] == socket.inet_aton("127.0.0.1"), "Xauthority IPv4 address must be raw loopback bytes"
                    assert internet[2] == b"100", "Xauthority IPv4 display number is wrong"
                    assert internet[3] == b"MIT-MAGIC-COOKIE-1", "Xauthority IPv4 protocol is wrong"
                    assert len(internet[4]) == 16, "Xauthority cookie must be exactly 128 bits"
                    assert wildcard[0] == 65535, f"Expected FamilyWild (65535), got {wildcard[0]}"
                    assert wildcard[1] == b"", "FamilyWild address must be empty"
                    assert wildcard[2] == b"100", "FamilyWild display number is wrong"
                    assert wildcard[3] == b"MIT-MAGIC-COOKIE-1", "FamilyWild protocol is wrong"
                    assert wildcard[4] == internet[4], "FamilyWild and IPv4 records must use the same per-session cookie"
                    print("XAUTHORITY_IPV4_AND_FAMILY_WILD_COOKIE_FORMAT_OK")
                    PY
                    grep -Fxq 'display=127.0.0.1:100' /tmp/oreshnik-xfce-session-ready

                    # An explicitly empty authority file prevents libX11 from falling
                    # back to the default /root/.Xauthority search path.
                    : > /tmp/oreshnik-empty-Xauthority
                    if DISPLAY=127.0.0.1:100 XAUTHORITY=/tmp/oreshnik-empty-Xauthority \
                       xdpyinfo -display 127.0.0.1:100 >/dev/null 2>&1; then
                      echo UNAUTHENTICATED_X11_CLIENT_WAS_ACCEPTED
                      exit 41
                    fi

                    # The same client succeeds with the per-session MIT cookie.
                    DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority xdpyinfo -display 127.0.0.1:100 >/tmp/oreshnik-native-xdpyinfo.txt
                    grep -q 'dimensions:' /tmp/oreshnik-native-xdpyinfo.txt
                    grep -q 'depth of root window' /tmp/oreshnik-native-xdpyinfo.txt
                    # Check only the stable root here; XFCE child windows may disappear
                    # while xwininfo walks the tree immediately after Activity recreation.
                    xwininfo -display 127.0.0.1:100 -root >/tmp/oreshnik-native-root-window.txt
                    grep -Eqi 'Window id:.*root window' /tmp/oreshnik-native-root-window.txt
                    echo NATIVE_X11_COOKIE_AUTH_AND_DISPLAY_OK
                """.trimIndent())
                assertTrue("Native X11 authentication or display query failed: " + x11Check.take(5000),
                    x11Check.contains("NATIVE_X11_COOKIE_AUTH_AND_DISPLAY_OK"))

                val sessionCheck = runWorkspace(commandTool, """
                    set -eu
                    wm_ready=false
                    wm_attempt=0
                    while [ "${'$'}wm_attempt" -lt 8 ]; do
                      wm_attempt=${'$'}((wm_attempt + 1))
                      if DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
                           timeout 4s xdpyinfo -display 127.0.0.1:100 \
                           >/tmp/oreshnik-native-wm-xdpyinfo.txt 2>&1 &&
                         DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
                           timeout 4s xprop -display 127.0.0.1:100 -root _NET_SUPPORTING_WM_CHECK \
                           >/tmp/oreshnik-native-wm-check.txt 2>&1 &&
                         grep -q 'window id #' /tmp/oreshnik-native-wm-check.txt; then
                        wm_ready=true
                        break
                      fi
                      sleep 1
                    done
                    if [ "${'$'}wm_ready" != true ]; then
                      echo "X11/WM probe still failed after ${'$'}wm_attempt attempts."
                      cat /tmp/oreshnik-native-wm-xdpyinfo.txt || true
                      cat /tmp/oreshnik-native-wm-check.txt || true
                      xwininfo -display 127.0.0.1:100 -root \
                        >/tmp/oreshnik-native-wm-root.txt 2>&1 || true
                      cat /tmp/oreshnik-native-wm-root.txt || true
                      exit 1
                    fi
                    cat /tmp/oreshnik-native-wm-check.txt
                    grep -q 'xfce4-session=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfce4-panel=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfdesktop=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfwm4=' /tmp/oreshnik-xfce-session-ready
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog)
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      thunar /workspace >/tmp/oreshnik-native-desktop-smoke/thunar.log 2>&1 &
                      mousepad /tmp/oreshnik-native-desktop-smoke/editor-test.txt >/tmp/oreshnik-native-desktop-smoke/mousepad.log 2>&1 &
                      xfce4-terminal --disable-server --title="Oreshnik Native X11 Terminal" --command="sh -c \"printf TERMINAL_WINDOW_OK > /tmp/oreshnik-native-desktop-smoke/terminal-marker; sleep 30\"" >/tmp/oreshnik-native-desktop-smoke/terminal.log 2>&1 &
                      cleanup() {
                        pkill -x thunar 2>/dev/null || true
                        pkill -x mousepad 2>/dev/null || true
                        pkill -x xfce4-terminal 2>/dev/null || true
                      }
                      trap cleanup EXIT
                      marker_ready=false
                      launch_attempt=0
                      while [ "${'$'}launch_attempt" -lt 8 ]; do
                        launch_attempt=$((launch_attempt + 1))
                        if test -s /tmp/oreshnik-native-desktop-smoke/terminal-marker; then
                          marker_ready=true
                          break
                        fi
                        sleep 1
                      done
                      if [ "${'$'}marker_ready" != true ]; then
                        echo "Terminal did not start its command within ${'$'}launch_attempt seconds."
                        cat /tmp/oreshnik-native-desktop-smoke/terminal.log || true
                        exit 1
                      fi
                      windows_ready=false
                      attempt=0
                      while [ "${'$'}attempt" -lt 12 ]; do
                        attempt=$((attempt + 1))
                        # Retry transient BadWindow responses while XFCE maps client windows.
                        if xwininfo -display 127.0.0.1:100 -root -tree \
                             >/tmp/oreshnik-native-desktop-smoke/windows.txt \
                             2>/tmp/oreshnik-native-desktop-smoke/xwininfo-error.txt; then
                          if grep -Eqi "File Manager|Thunar" /tmp/oreshnik-native-desktop-smoke/windows.txt &&
                             grep -qi "Mousepad" /tmp/oreshnik-native-desktop-smoke/windows.txt &&
                             grep -qi "Oreshnik Native X11 Terminal" /tmp/oreshnik-native-desktop-smoke/windows.txt; then
                            windows_ready=true
                            break
                          fi
                        fi
                        sleep 1
                      done
                      if [ "${'$'}windows_ready" != true ]; then
                        echo "GUI windows did not appear in a stable X11 tree after ${'$'}attempt attempts."
                        cat /tmp/oreshnik-native-desktop-smoke/xwininfo-error.txt || true
                        cat /tmp/oreshnik-native-desktop-smoke/windows.txt || true
                        cat /tmp/oreshnik-native-desktop-smoke/thunar.log || true
                        cat /tmp/oreshnik-native-desktop-smoke/mousepad.log || true
                        cat /tmp/oreshnik-native-desktop-smoke/terminal.log || true
                        exit 1
                      fi
                      echo NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK
                      cat /tmp/oreshnik-native-desktop-smoke/windows.txt
                    '
                """.trimIndent(), timeoutSeconds = 45)
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching { instrumentation.runOnMainSync { activity.finish() } }
                }
                // Explicitly request service cleanup even if Activity startup failed before
                // it recorded desktopServiceStarted. Verify both the native port and service state.
                UbuntuDesktopService.stop(context)
                val stopped = waitUntil(20_000L) {
                    !canConnect(NativeX11DesktopActivity.X11_PORT, 200) &&
                        !UbuntuDesktopService.isSessionActive(context)
                }
                assertTrue(
                    "Native X11 listener or Ubuntu foreground service remained active after test cleanup.",
                    stopped
                )
                instrumentation.removeMonitor(monitor)
            }
        }
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null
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
        val desktopDiagnostics = diagnosticLog?.takeIf { it.isFile }?.let { log ->
            "\nDesktop session log (last 12000 chars):\n" +
                runCatching { log.readText().takeLast(12000) }
                    .getOrElse { "Unable to read desktop session log: ${it.message}" }
        }.orEmpty()
        assertTrue(
            "Ubuntu workspace command failed: " + result.output.take(3500) + desktopDiagnostics,
            result.success && result.output.contains("Exit code: 0")
        )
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
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), timeoutMs) }
        true
    }.getOrDefault(false)

    private fun findScreenView(root: View): ScreenView? {
        if (root is ScreenView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findScreenView(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
}wm_attempt" -lt 8 ]; do
                      wm_attempt=$((wm_attempt + 1))
                      if DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
                           timeout 4s xdpyinfo -display 127.0.0.1:100 \
                           >/tmp/oreshnik-native-wm-xdpyinfo.txt 2>&1 &&
                         DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
                           timeout 4s xprop -display 127.0.0.1:100 -root _NET_SUPPORTING_WM_CHECK \
                           >/tmp/oreshnik-native-wm-check.txt 2>&1 &&
                         grep -q 'window id #' /tmp/oreshnik-native-wm-check.txt; then
                        wm_ready=true
                        break
                      fi
                      sleep 1
                    done
                    if [ "${'
                    grep -q 'xfce4-session=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfce4-panel=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfdesktop=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfwm4=' /tmp/oreshnik-xfce-session-ready
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog)
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      thunar /workspace >/tmp/oreshnik-native-desktop-smoke/thunar.log 2>&1 &
                      mousepad /tmp/oreshnik-native-desktop-smoke/editor-test.txt >/tmp/oreshnik-native-desktop-smoke/mousepad.log 2>&1 &
                      xfce4-terminal --disable-server --title="Oreshnik Native X11 Terminal" --command="sh -c \"printf TERMINAL_WINDOW_OK > /tmp/oreshnik-native-desktop-smoke/terminal-marker; sleep 30\"" >/tmp/oreshnik-native-desktop-smoke/terminal.log 2>&1 &
                      cleanup() {
                        pkill -x thunar 2>/dev/null || true
                        pkill -x mousepad 2>/dev/null || true
                        pkill -x xfce4-terminal 2>/dev/null || true
                      }
                      trap cleanup EXIT
                      marker_ready=false
                      launch_attempt=0
                      while [ "${'$'}launch_attempt" -lt 8 ]; do
                        launch_attempt=$((launch_attempt + 1))
                        if test -s /tmp/oreshnik-native-desktop-smoke/terminal-marker; then
                          marker_ready=true
                          break
                        fi
                        sleep 1
                      done
                      if [ "${'$'}marker_ready" != true ]; then
                        echo "Terminal did not start its command within ${'$'}launch_attempt seconds."
                        cat /tmp/oreshnik-native-desktop-smoke/terminal.log || true
                        exit 1
                      fi
                      windows_ready=false
                      attempt=0
                      while [ "${'$'}attempt" -lt 12 ]; do
                        attempt=$((attempt + 1))
                        # Retry transient BadWindow responses while XFCE maps client windows.
                        if xwininfo -display 127.0.0.1:100 -root -tree \
                             >/tmp/oreshnik-native-desktop-smoke/windows.txt \
                             2>/tmp/oreshnik-native-desktop-smoke/xwininfo-error.txt; then
                          if grep -Eqi "File Manager|Thunar" /tmp/oreshnik-native-desktop-smoke/windows.txt &&
                             grep -qi "Mousepad" /tmp/oreshnik-native-desktop-smoke/windows.txt &&
                             grep -qi "Oreshnik Native X11 Terminal" /tmp/oreshnik-native-desktop-smoke/windows.txt; then
                            windows_ready=true
                            break
                          fi
                        fi
                        sleep 1
                      done
                      if [ "${'$'}windows_ready" != true ]; then
                        echo "GUI windows did not appear in a stable X11 tree after ${'$'}attempt attempts."
                        cat /tmp/oreshnik-native-desktop-smoke/xwininfo-error.txt || true
                        cat /tmp/oreshnik-native-desktop-smoke/windows.txt || true
                        cat /tmp/oreshnik-native-desktop-smoke/thunar.log || true
                        cat /tmp/oreshnik-native-desktop-smoke/mousepad.log || true
                        cat /tmp/oreshnik-native-desktop-smoke/terminal.log || true
                        exit 1
                      fi
                      echo NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK
                      cat /tmp/oreshnik-native-desktop-smoke/windows.txt
                    '
                """.trimIndent(), timeoutSeconds = 45)
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching { instrumentation.runOnMainSync { activity.finish() } }
                }
                // Explicitly request service cleanup even if Activity startup failed before
                // it recorded desktopServiceStarted. Verify both the native port and service state.
                UbuntuDesktopService.stop(context)
                val stopped = waitUntil(20_000L) {
                    !canConnect(NativeX11DesktopActivity.X11_PORT, 200) &&
                        !UbuntuDesktopService.isSessionActive(context)
                }
                assertTrue(
                    "Native X11 listener or Ubuntu foreground service remained active after test cleanup.",
                    stopped
                )
                instrumentation.removeMonitor(monitor)
            }
        }
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null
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
        val desktopDiagnostics = diagnosticLog?.takeIf { it.isFile }?.let { log ->
            "\nDesktop session log (last 12000 chars):\n" +
                runCatching { log.readText().takeLast(12000) }
                    .getOrElse { "Unable to read desktop session log: ${it.message}" }
        }.orEmpty()
        assertTrue(
            "Ubuntu workspace command failed: " + result.output.take(3500) + desktopDiagnostics,
            result.success && result.output.contains("Exit code: 0")
        )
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
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), timeoutMs) }
        true
    }.getOrDefault(false)

    private fun findScreenView(root: View): ScreenView? {
        if (root is ScreenView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findScreenView(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
}wm_ready" != true ]; then
                      echo "X11/WM probe still failed after ${'
                    grep -q 'xfce4-session=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfce4-panel=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfdesktop=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfwm4=' /tmp/oreshnik-xfce-session-ready
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog)
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      thunar /workspace >/tmp/oreshnik-native-desktop-smoke/thunar.log 2>&1 &
                      mousepad /tmp/oreshnik-native-desktop-smoke/editor-test.txt >/tmp/oreshnik-native-desktop-smoke/mousepad.log 2>&1 &
                      xfce4-terminal --disable-server --title="Oreshnik Native X11 Terminal" --command="sh -c \"printf TERMINAL_WINDOW_OK > /tmp/oreshnik-native-desktop-smoke/terminal-marker; sleep 30\"" >/tmp/oreshnik-native-desktop-smoke/terminal.log 2>&1 &
                      cleanup() {
                        pkill -x thunar 2>/dev/null || true
                        pkill -x mousepad 2>/dev/null || true
                        pkill -x xfce4-terminal 2>/dev/null || true
                      }
                      trap cleanup EXIT
                      marker_ready=false
                      launch_attempt=0
                      while [ "${'$'}launch_attempt" -lt 8 ]; do
                        launch_attempt=$((launch_attempt + 1))
                        if test -s /tmp/oreshnik-native-desktop-smoke/terminal-marker; then
                          marker_ready=true
                          break
                        fi
                        sleep 1
                      done
                      if [ "${'$'}marker_ready" != true ]; then
                        echo "Terminal did not start its command within ${'$'}launch_attempt seconds."
                        cat /tmp/oreshnik-native-desktop-smoke/terminal.log || true
                        exit 1
                      fi
                      windows_ready=false
                      attempt=0
                      while [ "${'$'}attempt" -lt 12 ]; do
                        attempt=$((attempt + 1))
                        # Retry transient BadWindow responses while XFCE maps client windows.
                        if xwininfo -display 127.0.0.1:100 -root -tree \
                             >/tmp/oreshnik-native-desktop-smoke/windows.txt \
                             2>/tmp/oreshnik-native-desktop-smoke/xwininfo-error.txt; then
                          if grep -Eqi "File Manager|Thunar" /tmp/oreshnik-native-desktop-smoke/windows.txt &&
                             grep -qi "Mousepad" /tmp/oreshnik-native-desktop-smoke/windows.txt &&
                             grep -qi "Oreshnik Native X11 Terminal" /tmp/oreshnik-native-desktop-smoke/windows.txt; then
                            windows_ready=true
                            break
                          fi
                        fi
                        sleep 1
                      done
                      if [ "${'$'}windows_ready" != true ]; then
                        echo "GUI windows did not appear in a stable X11 tree after ${'$'}attempt attempts."
                        cat /tmp/oreshnik-native-desktop-smoke/xwininfo-error.txt || true
                        cat /tmp/oreshnik-native-desktop-smoke/windows.txt || true
                        cat /tmp/oreshnik-native-desktop-smoke/thunar.log || true
                        cat /tmp/oreshnik-native-desktop-smoke/mousepad.log || true
                        cat /tmp/oreshnik-native-desktop-smoke/terminal.log || true
                        exit 1
                      fi
                      echo NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK
                      cat /tmp/oreshnik-native-desktop-smoke/windows.txt
                    '
                """.trimIndent(), timeoutSeconds = 45)
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching { instrumentation.runOnMainSync { activity.finish() } }
                }
                // Explicitly request service cleanup even if Activity startup failed before
                // it recorded desktopServiceStarted. Verify both the native port and service state.
                UbuntuDesktopService.stop(context)
                val stopped = waitUntil(20_000L) {
                    !canConnect(NativeX11DesktopActivity.X11_PORT, 200) &&
                        !UbuntuDesktopService.isSessionActive(context)
                }
                assertTrue(
                    "Native X11 listener or Ubuntu foreground service remained active after test cleanup.",
                    stopped
                )
                instrumentation.removeMonitor(monitor)
            }
        }
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null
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
        val desktopDiagnostics = diagnosticLog?.takeIf { it.isFile }?.let { log ->
            "\nDesktop session log (last 12000 chars):\n" +
                runCatching { log.readText().takeLast(12000) }
                    .getOrElse { "Unable to read desktop session log: ${it.message}" }
        }.orEmpty()
        assertTrue(
            "Ubuntu workspace command failed: " + result.output.take(3500) + desktopDiagnostics,
            result.success && result.output.contains("Exit code: 0")
        )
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
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), timeoutMs) }
        true
    }.getOrDefault(false)

    private fun findScreenView(root: View): ScreenView? {
        if (root is ScreenView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findScreenView(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
}wm_attempt attempts."
                      cat /tmp/oreshnik-native-wm-xdpyinfo.txt || true
                      cat /tmp/oreshnik-native-wm-check.txt || true
                      xwininfo -display 127.0.0.1:100 -root \
                        >/tmp/oreshnik-native-wm-root.txt 2>&1 || true
                      cat /tmp/oreshnik-native-wm-root.txt || true
                      exit 1
                    fi
                    cat /tmp/oreshnik-native-wm-check.txt
                    grep -q 'xfce4-session=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfce4-panel=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfdesktop=' /tmp/oreshnik-xfce-session-ready
                    grep -q 'xfwm4=' /tmp/oreshnik-xfce-session-ready
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog)
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      thunar /workspace >/tmp/oreshnik-native-desktop-smoke/thunar.log 2>&1 &
                      mousepad /tmp/oreshnik-native-desktop-smoke/editor-test.txt >/tmp/oreshnik-native-desktop-smoke/mousepad.log 2>&1 &
                      xfce4-terminal --disable-server --title="Oreshnik Native X11 Terminal" --command="sh -c \"printf TERMINAL_WINDOW_OK > /tmp/oreshnik-native-desktop-smoke/terminal-marker; sleep 30\"" >/tmp/oreshnik-native-desktop-smoke/terminal.log 2>&1 &
                      cleanup() {
                        pkill -x thunar 2>/dev/null || true
                        pkill -x mousepad 2>/dev/null || true
                        pkill -x xfce4-terminal 2>/dev/null || true
                      }
                      trap cleanup EXIT
                      marker_ready=false
                      launch_attempt=0
                      while [ "${'$'}launch_attempt" -lt 8 ]; do
                        launch_attempt=$((launch_attempt + 1))
                        if test -s /tmp/oreshnik-native-desktop-smoke/terminal-marker; then
                          marker_ready=true
                          break
                        fi
                        sleep 1
                      done
                      if [ "${'$'}marker_ready" != true ]; then
                        echo "Terminal did not start its command within ${'$'}launch_attempt seconds."
                        cat /tmp/oreshnik-native-desktop-smoke/terminal.log || true
                        exit 1
                      fi
                      windows_ready=false
                      attempt=0
                      while [ "${'$'}attempt" -lt 12 ]; do
                        attempt=$((attempt + 1))
                        # Retry transient BadWindow responses while XFCE maps client windows.
                        if xwininfo -display 127.0.0.1:100 -root -tree \
                             >/tmp/oreshnik-native-desktop-smoke/windows.txt \
                             2>/tmp/oreshnik-native-desktop-smoke/xwininfo-error.txt; then
                          if grep -Eqi "File Manager|Thunar" /tmp/oreshnik-native-desktop-smoke/windows.txt &&
                             grep -qi "Mousepad" /tmp/oreshnik-native-desktop-smoke/windows.txt &&
                             grep -qi "Oreshnik Native X11 Terminal" /tmp/oreshnik-native-desktop-smoke/windows.txt; then
                            windows_ready=true
                            break
                          fi
                        fi
                        sleep 1
                      done
                      if [ "${'$'}windows_ready" != true ]; then
                        echo "GUI windows did not appear in a stable X11 tree after ${'$'}attempt attempts."
                        cat /tmp/oreshnik-native-desktop-smoke/xwininfo-error.txt || true
                        cat /tmp/oreshnik-native-desktop-smoke/windows.txt || true
                        cat /tmp/oreshnik-native-desktop-smoke/thunar.log || true
                        cat /tmp/oreshnik-native-desktop-smoke/mousepad.log || true
                        cat /tmp/oreshnik-native-desktop-smoke/terminal.log || true
                        exit 1
                      fi
                      echo NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK
                      cat /tmp/oreshnik-native-desktop-smoke/windows.txt
                    '
                """.trimIndent(), timeoutSeconds = 45)
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching { instrumentation.runOnMainSync { activity.finish() } }
                }
                // Explicitly request service cleanup even if Activity startup failed before
                // it recorded desktopServiceStarted. Verify both the native port and service state.
                UbuntuDesktopService.stop(context)
                val stopped = waitUntil(20_000L) {
                    !canConnect(NativeX11DesktopActivity.X11_PORT, 200) &&
                        !UbuntuDesktopService.isSessionActive(context)
                }
                assertTrue(
                    "Native X11 listener or Ubuntu foreground service remained active after test cleanup.",
                    stopped
                )
                instrumentation.removeMonitor(monitor)
            }
        }
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null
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
        val desktopDiagnostics = diagnosticLog?.takeIf { it.isFile }?.let { log ->
            "\nDesktop session log (last 12000 chars):\n" +
                runCatching { log.readText().takeLast(12000) }
                    .getOrElse { "Unable to read desktop session log: ${it.message}" }
        }.orEmpty()
        assertTrue(
            "Ubuntu workspace command failed: " + result.output.take(3500) + desktopDiagnostics,
            result.success && result.output.contains("Exit code: 0")
        )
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
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), timeoutMs) }
        true
    }.getOrDefault(false)

    private fun findScreenView(root: View): ScreenView? {
        if (root is ScreenView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findScreenView(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
