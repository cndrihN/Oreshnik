package com.cndrih.oreshnik.desktop

import android.app.Instrumentation
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.core.view.GravityCompat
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        val mainMonitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        var mainActivity: MainActivity? = null
        var desktopActivity: NativeX11DesktopActivity? = null
        val desktopLog = File(ubuntu.persistentLogDirectory, "desktop-session.log")
        // Never allow a stale READY marker from a previous attempt to satisfy this run.
        desktopLog.writeText("")

        try {
            // The stock ActivityScenario launcher waits for the global main queue to become idle.
            // MainActivity's startup/empty states animate continuously, so the idle barrier can
            // stay pending on Android 16/Redroid even after it is resumed. Start the real Activity
            // directly and synchronize through bounded main-looper callbacks instead.
            context.startActivity(Intent(context, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            })
            mainActivity = instrumentation.waitForMonitorWithTimeout(mainMonitor, 20_000L)
                as? MainActivity
            assertNotNull("Starting MainActivity did not create the real application shell.", mainActivity)

            try {
                val shellReady = waitUntil(45_000L) {
                    var ready = false
                    runOnMain("inspect MainActivity drawer readiness") {
                        val activity = requireNotNull(mainActivity)
                        ready = activity.appDrawer.isLaidOut &&
                            activity.drawerRows[R.id.nav_ubuntu_desktop] != null
                    }
                    ready
                }
                assertTrue("MainActivity did not expose its Ubuntu desktop drawer entry.", shellReady)

                runOnMain("open Ubuntu desktop drawer item") {
                    val activity = requireNotNull(mainActivity)
                    activity.appDrawer.openDrawer(GravityCompat.START, false)
                    val desktopRow = activity.drawerRows[R.id.nav_ubuntu_desktop]
                    assertNotNull("Ubuntu desktop drawer item is missing.", desktopRow)
                    assertTrue("Ubuntu desktop drawer item did not accept a click.", desktopRow!!.performClick())
                }

                desktopActivity = instrumentation.waitForMonitorWithTimeout(monitor, 15_000L)
                    as? NativeX11DesktopActivity
                assertNotNull("Selecting Ubuntu desktop did not open the native X11 Activity.", desktopActivity)

                // Stop waiting as soon as the native startup script reports either
                // readiness or a terminal startup failure. Previously the test waited
                // the full 90 seconds even when the service had already exited.
                val nativeStartupFinished = waitUntil(90_000L) {
                    desktopLog.isFile && runCatching {
                        val log = desktopLog.readText()
                        log.contains("NATIVE_X11_XFCE_READY") ||
                            log.contains("NATIVE_XFCE_STARTUP_FAILED")
                    }.getOrDefault(false)
                }
                val nativeStartupLog = desktopLog.takeIf { it.isFile }
                    ?.let { runCatching { it.readText().takeLast(12_000) }.getOrDefault("(unable to read desktop-session.log)") }
                    .orEmpty()
                assertTrue(
                    "Native X11/XFCE startup did not finish within 90 seconds. " +
                        "desktop-session.log: $nativeStartupLog",
                    nativeStartupFinished
                )
                assertTrue(
                    "Native X11/XFCE startup failed. desktop-session.log: $nativeStartupLog",
                    nativeStartupLog.contains("NATIVE_X11_XFCE_READY") &&
                        !nativeStartupLog.contains("NATIVE_XFCE_STARTUP_FAILED")
                )
                assertTrue(
                    "Native XFCE did not create a Glycin-free GdkPixbuf loader cache. " +
                        desktopLog.readText().takeLast(8_000),
                    desktopLog.readText().contains("NATIVE_GDK_PIXBUF_CACHE_EXCLUDES_GLYCIN=1")
                )
                assertTrue(
                    "Native XFCE did not establish its private writable TMPDIR. " +
                        desktopLog.readText().takeLast(8_000),
                    desktopLog.readText().contains("NATIVE_XFCE_TMPDIR_READY=")
                )

                // Recreate the host Activity while XFCE is connected. The retained XServer,
                // port 6100 listener, X11 cookie and foreground service must survive it.
                val recreationMonitor = instrumentation.addMonitor(
                    NativeX11DesktopActivity::class.java.name, null, false
                )
                try {
                    runOnMain("recreate native X11 Activity") {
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
                runOnMain("inspect native X11 Activity state") {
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
                    runOnMain("sample native X11 surface geometry") {
                        val view = findScreenView(requireNotNull(desktopActivity).window.decorView)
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
                    // GdkPixbuf helper tools are not all exposed on PATH in Ubuntu 26.04.
                    // The service resolves them by path and validates the SVG decode output.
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

                    # Verify the session cache contains librsvg but no Glycin loader.
                    test -s /tmp/oreshnik-gdk-pixbuf-loaders.cache
                    grep -Eq 'libpixbufloader[_-]svg\.so' /tmp/oreshnik-gdk-pixbuf-loaders.cache
                    if grep -qi glycin /tmp/oreshnik-gdk-pixbuf-loaders.cache; then
                      echo "GdkPixbuf cache still contains a Glycin module."
                      exit 42
                    fi
                    test -s /tmp/oreshnik-native-svg-loader-smoke.out
                    echo NATIVE_X11_LIBRSVG_LOADER_CACHE_AND_SVG_DECODE_OK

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
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("Native X11 authentication or display query failed: " + x11Check.take(5000),
                    x11Check.contains("NATIVE_X11_COOKIE_AUTH_AND_DISPLAY_OK"))
                val desktopSessionStillActive = UbuntuDesktopService.isSessionActive(context)
                val desktopFailureDiagnostics = if (desktopSessionStillActive) {
                    ""
                } else {
                    val wrapperLog = runCatching { desktopLog.readText().takeLast(9_000) }
                        .getOrDefault("(unable to read desktop-session.log)")
                    val xfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log")
                    val xfceDiagnostics = runCatching {
                        xfceLog.takeIf { it.isFile }?.readText()?.takeLast(9_000)
                    }.getOrNull().orEmpty()
                    "\nDesktop wrapper log:\n$wrapperLog\nNative XFCE log:\n$xfceDiagnostics"
                }
                assertTrue(
                    "A short-lived Ubuntu workspace command stopped the foreground XFCE session." +
                        desktopFailureDiagnostics,
                    desktopSessionStillActive
                )
                assertTrue(
                    "A short-lived Ubuntu workspace command closed the embedded X11 listener.",
                    canConnect(NativeX11DesktopActivity.X11_PORT, 500)
                )

                val sessionCheck = runWorkspace(commandTool, """
                    set -eu
                    wm_ready=false
                    wm_attempt=0
                    while [ "${'$'}wm_attempt" -lt 8 ]; do
                      wm_attempt=${'$'}((wm_attempt + 1))
                      # Clear service-startup probe output before each independent attempt.
                      : > /tmp/oreshnik-native-wm-xdpyinfo.txt
                      : > /tmp/oreshnik-native-wm-check.txt
                      if DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
                           timeout 4s xdpyinfo -display 127.0.0.1:100 \
                           >/tmp/oreshnik-native-wm-xdpyinfo.txt 2>&1; then
                        xdpyinfo_exit=0
                      else
                        xdpyinfo_exit=${'$'}?
                      fi
                      # Always run xprop, even when xdpyinfo fails, so its exit code and
                      # fresh output are available instead of accidentally reusing old data.
                      if DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
                           timeout 4s xprop -display 127.0.0.1:100 -root _NET_SUPPORTING_WM_CHECK \
                           >/tmp/oreshnik-native-wm-check.txt 2>&1; then
                        xprop_exit=0
                      else
                        xprop_exit=${'$'}?
                      fi
                      if grep -q 'window id #' /tmp/oreshnik-native-wm-check.txt; then
                        wm_marker_exit=0
                      else
                        wm_marker_exit=${'$'}?
                      fi
                      printf 'NATIVE_XFCE_WM_PROBE attempt=%s xdpyinfo_exit=%s xprop_exit=%s wm_marker_exit=%s\n' \
                        "${'$'}wm_attempt" "${'$'}xdpyinfo_exit" "${'$'}xprop_exit" "${'$'}wm_marker_exit"
                      if [ "${'$'}xdpyinfo_exit" -eq 0 ] &&
                         [ "${'$'}xprop_exit" -eq 0 ] &&
                         [ "${'$'}wm_marker_exit" -eq 0 ]; then
                        wm_ready=true
                        break
                      fi
                      sleep 1
                    done
                    if [ "${'$'}wm_ready" != true ]; then
                      : > /tmp/oreshnik-native-wm-root.txt
                      if xwininfo -display 127.0.0.1:100 -root \
                           >/tmp/oreshnik-native-wm-root.txt 2>&1; then
                        xwininfo_exit=0
                      else
                        xwininfo_exit=${'$'}?
                      fi
                      echo "X11/WM probe still failed after ${'$'}wm_attempt attempts."
                      printf 'NATIVE_XFCE_WM_FINAL_PROBES xdpyinfo_exit=%s xprop_exit=%s xwininfo_exit=%s\n' \
                        "${'$'}xdpyinfo_exit" "${'$'}xprop_exit" "${'$'}xwininfo_exit"
                      cat /tmp/oreshnik-native-wm-xdpyinfo.txt || true
                      cat /tmp/oreshnik-native-wm-check.txt || true
                      cat /tmp/oreshnik-native-wm-root.txt || true
                      ps -ef || true
                      exit 1
                    fi

                    session_ready_file=/tmp/oreshnik-xfce-session-ready
                    if [ ! -s "${'$'}session_ready_file" ]; then
                      echo "XFCE startup PID marker is missing or empty: ${'$'}session_ready_file"
                      exit 1
                    fi
                    for component in xfce4-session xfce4-panel xfdesktop xfwm4; do
                      pid="$(sed -n "s/^${'$'}component=//p" "${'$'}session_ready_file" | head -n 1)"
                      case "${'$'}pid" in
                        ''|*[!0-9]*)
                          echo "Missing or invalid PID for ${'$'}component: '${'$'}pid'"
                          cat "${'$'}session_ready_file" || true
                          exit 1
                          ;;
                      esac
                      if ! kill -0 "${'$'}pid" 2>/dev/null; then
                        echo "XFCE component ${'$'}component PID ${'$'}pid is no longer alive."
                        ps -ef || true
                        exit 1
                      fi
                      process_name="$(ps -p "${'$'}pid" -o comm= | tr -d '[:space:]' || true)"
                      if [ "${'$'}process_name" != "${'$'}component" ]; then
                        echo "XFCE component PID mismatch: expected ${'$'}component, found '${'$'}process_name' for PID ${'$'}pid."
                        ps -p "${'$'}pid" -o pid=,comm=,args= || true
                        exit 1
                      fi
                      printf 'NATIVE_XFCE_PROCESS_ALIVE component=%s pid=%s\n' "${'$'}component" "${'$'}pid"
                    done
                    for component in xfce4-panel xfdesktop xfwm4; do
                      pid="$(pgrep -xo "${'
                    echo NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1
                    cat /tmp/oreshnik-native-wm-check.txt
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1") &&
                        sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      # WorkspaceCommandTool starts a separate PRoot process and D-Bus
                      # session, so propagate the verified Glycin-free cache to activated apps.
                      export GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache
                      dbus-update-activation-environment DISPLAY XAUTHORITY GDK_PIXBUF_MODULE_FILE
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
                """.trimIndent(), timeoutSeconds = 45, diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching {
                        runOnMain("finish native X11 Activity") { activity.finish() }
                    }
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
        } finally {
            mainActivity?.let { activity ->
                runCatching {
                    runOnMain("finish MainActivity") { activity.finish() }
                }
            }
            instrumentation.removeMonitor(mainMonitor)
        }
    }

    private fun assertNativeDesktopSessionAlive(
        desktopLog: File,
        nativeXfceLog: File?
    ) {
        val wrapperLog = runCatching {
            desktopLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        val exitCode = Regex("(?m)^NATIVE_XFCE_SESSION_EXIT_CODE=(-?\\d+)\\s*$")
            .find(wrapperLog)?.groupValues?.getOrNull(1)
        val failureLog = File(
            desktopLog.absoluteFile.parentFile,
            "native-xfce-startup-failure.log"
        )
        val startupFailure = runCatching {
            failureLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        if (exitCode == null && !startupFailure.contains("NATIVE_XFCE_STARTUP_FAILED")) return

        val nativeLog = runCatching {
            nativeXfceLog?.takeIf { it.isFile }?.readText()?.takeLast(16_000)
        }.getOrNull().orEmpty()
        throw AssertionError(buildString {
            appendLine("Native XFCE desktop session exited before the regression check completed.")
            exitCode?.let { appendLine("NATIVE_XFCE_SESSION_EXIT_CODE=$it") }
            if (exitCode == "134") appendLine("Exit 134 indicates SIGABRT (signal 6).")
            if (startupFailure.isNotBlank()) {
                appendLine("Native XFCE startup failure marker:")
                appendLine(startupFailure.takeLast(4_000))
            }
            appendLine("Native XFCE process log:")
            appendLine(nativeLog.ifBlank { "(empty, missing, or unreadable)" })
            appendLine("Desktop wrapper log tail:")
            appendLine(wrapperLog.takeLast(12_000).ifBlank { "(empty or unavailable)" })
        })
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null,
        nativeXfceLog: File? = null
    ): String {
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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

    /**
     * Runs one bounded action on Android's main looper without waiting for global queue idleness.
     * Animated screens and the native X11 surface can keep frame callbacks scheduled indefinitely;
     * explicit callbacks still provide deterministic synchronization with the UI thread.
     */
    private fun runOnMain(
        operation: String,
        action: () -> Unit
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val handler = Handler(Looper.getMainLooper())
        check(handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }) { "Could not post '$operation' to Android's main looper." }
        if (!completed.await(5, TimeUnit.SECONDS)) {
            throw AssertionError(
                "Android's main looper did not process '$operation' within 5 seconds."
            )
        }
        failure.get()?.let { error ->
            throw AssertionError("Main-thread action '$operation' failed.", error)
        }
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
}component")"
                      if ! tr '\0' '\n' < "/proc/${'
                    echo NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1
                    cat /tmp/oreshnik-native-wm-check.txt
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1") &&
                        sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      # WorkspaceCommandTool starts a separate PRoot process and D-Bus
                      # session, so propagate the verified Glycin-free cache to activated apps.
                      export GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache
                      dbus-update-activation-environment DISPLAY XAUTHORITY GDK_PIXBUF_MODULE_FILE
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
                """.trimIndent(), timeoutSeconds = 45, diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching {
                        runOnMain("finish native X11 Activity") { activity.finish() }
                    }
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
        } finally {
            mainActivity?.let { activity ->
                runCatching {
                    runOnMain("finish MainActivity") { activity.finish() }
                }
            }
            instrumentation.removeMonitor(mainMonitor)
        }
    }

    private fun assertNativeDesktopSessionAlive(
        desktopLog: File,
        nativeXfceLog: File?
    ) {
        val wrapperLog = runCatching {
            desktopLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        val exitCode = Regex("(?m)^NATIVE_XFCE_SESSION_EXIT_CODE=(-?\\d+)\\s*$")
            .find(wrapperLog)?.groupValues?.getOrNull(1)
        val failureLog = File(
            desktopLog.absoluteFile.parentFile,
            "native-xfce-startup-failure.log"
        )
        val startupFailure = runCatching {
            failureLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        if (exitCode == null && !startupFailure.contains("NATIVE_XFCE_STARTUP_FAILED")) return

        val nativeLog = runCatching {
            nativeXfceLog?.takeIf { it.isFile }?.readText()?.takeLast(16_000)
        }.getOrNull().orEmpty()
        throw AssertionError(buildString {
            appendLine("Native XFCE desktop session exited before the regression check completed.")
            exitCode?.let { appendLine("NATIVE_XFCE_SESSION_EXIT_CODE=$it") }
            if (exitCode == "134") appendLine("Exit 134 indicates SIGABRT (signal 6).")
            if (startupFailure.isNotBlank()) {
                appendLine("Native XFCE startup failure marker:")
                appendLine(startupFailure.takeLast(4_000))
            }
            appendLine("Native XFCE process log:")
            appendLine(nativeLog.ifBlank { "(empty, missing, or unreadable)" })
            appendLine("Desktop wrapper log tail:")
            appendLine(wrapperLog.takeLast(12_000).ifBlank { "(empty or unavailable)" })
        })
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null,
        nativeXfceLog: File? = null
    ): String {
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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

    /**
     * Runs one bounded action on Android's main looper without waiting for global queue idleness.
     * Animated screens and the native X11 surface can keep frame callbacks scheduled indefinitely;
     * explicit callbacks still provide deterministic synchronization with the UI thread.
     */
    private fun runOnMain(
        operation: String,
        action: () -> Unit
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val handler = Handler(Looper.getMainLooper())
        check(handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }) { "Could not post '$operation' to Android's main looper." }
        if (!completed.await(5, TimeUnit.SECONDS)) {
            throw AssertionError(
                "Android's main looper did not process '$operation' within 5 seconds."
            )
        }
        failure.get()?.let { error ->
            throw AssertionError("Main-thread action '$operation' failed.", error)
        }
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
}pid/environ" |
                           grep -Fxq 'GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache'; then
                        echo "GTK process ${'
                    echo NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1
                    cat /tmp/oreshnik-native-wm-check.txt
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1") &&
                        sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      # WorkspaceCommandTool starts a separate PRoot process and D-Bus
                      # session, so propagate the verified Glycin-free cache to activated apps.
                      export GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache
                      dbus-update-activation-environment DISPLAY XAUTHORITY GDK_PIXBUF_MODULE_FILE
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
                """.trimIndent(), timeoutSeconds = 45, diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching {
                        runOnMain("finish native X11 Activity") { activity.finish() }
                    }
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
        } finally {
            mainActivity?.let { activity ->
                runCatching {
                    runOnMain("finish MainActivity") { activity.finish() }
                }
            }
            instrumentation.removeMonitor(mainMonitor)
        }
    }

    private fun assertNativeDesktopSessionAlive(
        desktopLog: File,
        nativeXfceLog: File?
    ) {
        val wrapperLog = runCatching {
            desktopLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        val exitCode = Regex("(?m)^NATIVE_XFCE_SESSION_EXIT_CODE=(-?\\d+)\\s*$")
            .find(wrapperLog)?.groupValues?.getOrNull(1)
        val failureLog = File(
            desktopLog.absoluteFile.parentFile,
            "native-xfce-startup-failure.log"
        )
        val startupFailure = runCatching {
            failureLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        if (exitCode == null && !startupFailure.contains("NATIVE_XFCE_STARTUP_FAILED")) return

        val nativeLog = runCatching {
            nativeXfceLog?.takeIf { it.isFile }?.readText()?.takeLast(16_000)
        }.getOrNull().orEmpty()
        throw AssertionError(buildString {
            appendLine("Native XFCE desktop session exited before the regression check completed.")
            exitCode?.let { appendLine("NATIVE_XFCE_SESSION_EXIT_CODE=$it") }
            if (exitCode == "134") appendLine("Exit 134 indicates SIGABRT (signal 6).")
            if (startupFailure.isNotBlank()) {
                appendLine("Native XFCE startup failure marker:")
                appendLine(startupFailure.takeLast(4_000))
            }
            appendLine("Native XFCE process log:")
            appendLine(nativeLog.ifBlank { "(empty, missing, or unreadable)" })
            appendLine("Desktop wrapper log tail:")
            appendLine(wrapperLog.takeLast(12_000).ifBlank { "(empty or unavailable)" })
        })
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null,
        nativeXfceLog: File? = null
    ): String {
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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

    /**
     * Runs one bounded action on Android's main looper without waiting for global queue idleness.
     * Animated screens and the native X11 surface can keep frame callbacks scheduled indefinitely;
     * explicit callbacks still provide deterministic synchronization with the UI thread.
     */
    private fun runOnMain(
        operation: String,
        action: () -> Unit
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val handler = Handler(Looper.getMainLooper())
        check(handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }) { "Could not post '$operation' to Android's main looper." }
        if (!completed.await(5, TimeUnit.SECONDS)) {
            throw AssertionError(
                "Android's main looper did not process '$operation' within 5 seconds."
            )
        }
        failure.get()?.let { error ->
            throw AssertionError("Main-thread action '$operation' failed.", error)
        }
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
}component (PID ${'
                    echo NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1
                    cat /tmp/oreshnik-native-wm-check.txt
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1") &&
                        sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      # WorkspaceCommandTool starts a separate PRoot process and D-Bus
                      # session, so propagate the verified Glycin-free cache to activated apps.
                      export GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache
                      dbus-update-activation-environment DISPLAY XAUTHORITY GDK_PIXBUF_MODULE_FILE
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
                """.trimIndent(), timeoutSeconds = 45, diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching {
                        runOnMain("finish native X11 Activity") { activity.finish() }
                    }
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
        } finally {
            mainActivity?.let { activity ->
                runCatching {
                    runOnMain("finish MainActivity") { activity.finish() }
                }
            }
            instrumentation.removeMonitor(mainMonitor)
        }
    }

    private fun assertNativeDesktopSessionAlive(
        desktopLog: File,
        nativeXfceLog: File?
    ) {
        val wrapperLog = runCatching {
            desktopLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        val exitCode = Regex("(?m)^NATIVE_XFCE_SESSION_EXIT_CODE=(-?\\d+)\\s*$")
            .find(wrapperLog)?.groupValues?.getOrNull(1)
        val failureLog = File(
            desktopLog.absoluteFile.parentFile,
            "native-xfce-startup-failure.log"
        )
        val startupFailure = runCatching {
            failureLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        if (exitCode == null && !startupFailure.contains("NATIVE_XFCE_STARTUP_FAILED")) return

        val nativeLog = runCatching {
            nativeXfceLog?.takeIf { it.isFile }?.readText()?.takeLast(16_000)
        }.getOrNull().orEmpty()
        throw AssertionError(buildString {
            appendLine("Native XFCE desktop session exited before the regression check completed.")
            exitCode?.let { appendLine("NATIVE_XFCE_SESSION_EXIT_CODE=$it") }
            if (exitCode == "134") appendLine("Exit 134 indicates SIGABRT (signal 6).")
            if (startupFailure.isNotBlank()) {
                appendLine("Native XFCE startup failure marker:")
                appendLine(startupFailure.takeLast(4_000))
            }
            appendLine("Native XFCE process log:")
            appendLine(nativeLog.ifBlank { "(empty, missing, or unreadable)" })
            appendLine("Desktop wrapper log tail:")
            appendLine(wrapperLog.takeLast(12_000).ifBlank { "(empty or unavailable)" })
        })
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null,
        nativeXfceLog: File? = null
    ): String {
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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

    /**
     * Runs one bounded action on Android's main looper without waiting for global queue idleness.
     * Animated screens and the native X11 surface can keep frame callbacks scheduled indefinitely;
     * explicit callbacks still provide deterministic synchronization with the UI thread.
     */
    private fun runOnMain(
        operation: String,
        action: () -> Unit
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val handler = Handler(Looper.getMainLooper())
        check(handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }) { "Could not post '$operation' to Android's main looper." }
        if (!completed.await(5, TimeUnit.SECONDS)) {
            throw AssertionError(
                "Android's main looper did not process '$operation' within 5 seconds."
            )
        }
        failure.get()?.let { error ->
            throw AssertionError("Main-thread action '$operation' failed.", error)
        }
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
}pid) did not inherit the verified Glycin-free GdkPixbuf cache."
                        tr '\0' '\n' < "/proc/${'
                    echo NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1
                    cat /tmp/oreshnik-native-wm-check.txt
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1") &&
                        sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      # WorkspaceCommandTool starts a separate PRoot process and D-Bus
                      # session, so propagate the verified Glycin-free cache to activated apps.
                      export GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache
                      dbus-update-activation-environment DISPLAY XAUTHORITY GDK_PIXBUF_MODULE_FILE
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
                """.trimIndent(), timeoutSeconds = 45, diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching {
                        runOnMain("finish native X11 Activity") { activity.finish() }
                    }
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
        } finally {
            mainActivity?.let { activity ->
                runCatching {
                    runOnMain("finish MainActivity") { activity.finish() }
                }
            }
            instrumentation.removeMonitor(mainMonitor)
        }
    }

    private fun assertNativeDesktopSessionAlive(
        desktopLog: File,
        nativeXfceLog: File?
    ) {
        val wrapperLog = runCatching {
            desktopLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        val exitCode = Regex("(?m)^NATIVE_XFCE_SESSION_EXIT_CODE=(-?\\d+)\\s*$")
            .find(wrapperLog)?.groupValues?.getOrNull(1)
        val failureLog = File(
            desktopLog.absoluteFile.parentFile,
            "native-xfce-startup-failure.log"
        )
        val startupFailure = runCatching {
            failureLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        if (exitCode == null && !startupFailure.contains("NATIVE_XFCE_STARTUP_FAILED")) return

        val nativeLog = runCatching {
            nativeXfceLog?.takeIf { it.isFile }?.readText()?.takeLast(16_000)
        }.getOrNull().orEmpty()
        throw AssertionError(buildString {
            appendLine("Native XFCE desktop session exited before the regression check completed.")
            exitCode?.let { appendLine("NATIVE_XFCE_SESSION_EXIT_CODE=$it") }
            if (exitCode == "134") appendLine("Exit 134 indicates SIGABRT (signal 6).")
            if (startupFailure.isNotBlank()) {
                appendLine("Native XFCE startup failure marker:")
                appendLine(startupFailure.takeLast(4_000))
            }
            appendLine("Native XFCE process log:")
            appendLine(nativeLog.ifBlank { "(empty, missing, or unreadable)" })
            appendLine("Desktop wrapper log tail:")
            appendLine(wrapperLog.takeLast(12_000).ifBlank { "(empty or unavailable)" })
        })
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null,
        nativeXfceLog: File? = null
    ): String {
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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

    /**
     * Runs one bounded action on Android's main looper without waiting for global queue idleness.
     * Animated screens and the native X11 surface can keep frame callbacks scheduled indefinitely;
     * explicit callbacks still provide deterministic synchronization with the UI thread.
     */
    private fun runOnMain(
        operation: String,
        action: () -> Unit
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val handler = Handler(Looper.getMainLooper())
        check(handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }) { "Could not post '$operation' to Android's main looper." }
        if (!completed.await(5, TimeUnit.SECONDS)) {
            throw AssertionError(
                "Android's main looper did not process '$operation' within 5 seconds."
            )
        }
        failure.get()?.let { error ->
            throw AssertionError("Main-thread action '$operation' failed.", error)
        }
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
}pid/environ" | grep -E '^(GDK_PIXBUF_MODULE_FILE|GLYCIN_DISABLE_SANDBOX)=' || true
                        exit 1
                      fi
                      printf 'NATIVE_XFCE_GDK_PIXBUF_CACHE_INHERITED component=%s pid=%s\n' "${'
                    echo NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1
                    cat /tmp/oreshnik-native-wm-check.txt
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1") &&
                        sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      # WorkspaceCommandTool starts a separate PRoot process and D-Bus
                      # session, so propagate the verified Glycin-free cache to activated apps.
                      export GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache
                      dbus-update-activation-environment DISPLAY XAUTHORITY GDK_PIXBUF_MODULE_FILE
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
                """.trimIndent(), timeoutSeconds = 45, diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching {
                        runOnMain("finish native X11 Activity") { activity.finish() }
                    }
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
        } finally {
            mainActivity?.let { activity ->
                runCatching {
                    runOnMain("finish MainActivity") { activity.finish() }
                }
            }
            instrumentation.removeMonitor(mainMonitor)
        }
    }

    private fun assertNativeDesktopSessionAlive(
        desktopLog: File,
        nativeXfceLog: File?
    ) {
        val wrapperLog = runCatching {
            desktopLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        val exitCode = Regex("(?m)^NATIVE_XFCE_SESSION_EXIT_CODE=(-?\\d+)\\s*$")
            .find(wrapperLog)?.groupValues?.getOrNull(1)
        val failureLog = File(
            desktopLog.absoluteFile.parentFile,
            "native-xfce-startup-failure.log"
        )
        val startupFailure = runCatching {
            failureLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        if (exitCode == null && !startupFailure.contains("NATIVE_XFCE_STARTUP_FAILED")) return

        val nativeLog = runCatching {
            nativeXfceLog?.takeIf { it.isFile }?.readText()?.takeLast(16_000)
        }.getOrNull().orEmpty()
        throw AssertionError(buildString {
            appendLine("Native XFCE desktop session exited before the regression check completed.")
            exitCode?.let { appendLine("NATIVE_XFCE_SESSION_EXIT_CODE=$it") }
            if (exitCode == "134") appendLine("Exit 134 indicates SIGABRT (signal 6).")
            if (startupFailure.isNotBlank()) {
                appendLine("Native XFCE startup failure marker:")
                appendLine(startupFailure.takeLast(4_000))
            }
            appendLine("Native XFCE process log:")
            appendLine(nativeLog.ifBlank { "(empty, missing, or unreadable)" })
            appendLine("Desktop wrapper log tail:")
            appendLine(wrapperLog.takeLast(12_000).ifBlank { "(empty or unavailable)" })
        })
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null,
        nativeXfceLog: File? = null
    ): String {
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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

    /**
     * Runs one bounded action on Android's main looper without waiting for global queue idleness.
     * Animated screens and the native X11 surface can keep frame callbacks scheduled indefinitely;
     * explicit callbacks still provide deterministic synchronization with the UI thread.
     */
    private fun runOnMain(
        operation: String,
        action: () -> Unit
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val handler = Handler(Looper.getMainLooper())
        check(handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }) { "Could not post '$operation' to Android's main looper." }
        if (!completed.await(5, TimeUnit.SECONDS)) {
            throw AssertionError(
                "Android's main looper did not process '$operation' within 5 seconds."
            )
        }
        failure.get()?.let { error ->
            throw AssertionError("Main-thread action '$operation' failed.", error)
        }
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
}component" "${'
                    echo NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1
                    cat /tmp/oreshnik-native-wm-check.txt
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1") &&
                        sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      # WorkspaceCommandTool starts a separate PRoot process and D-Bus
                      # session, so propagate the verified Glycin-free cache to activated apps.
                      export GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache
                      dbus-update-activation-environment DISPLAY XAUTHORITY GDK_PIXBUF_MODULE_FILE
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
                """.trimIndent(), timeoutSeconds = 45, diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching {
                        runOnMain("finish native X11 Activity") { activity.finish() }
                    }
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
        } finally {
            mainActivity?.let { activity ->
                runCatching {
                    runOnMain("finish MainActivity") { activity.finish() }
                }
            }
            instrumentation.removeMonitor(mainMonitor)
        }
    }

    private fun assertNativeDesktopSessionAlive(
        desktopLog: File,
        nativeXfceLog: File?
    ) {
        val wrapperLog = runCatching {
            desktopLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        val exitCode = Regex("(?m)^NATIVE_XFCE_SESSION_EXIT_CODE=(-?\\d+)\\s*$")
            .find(wrapperLog)?.groupValues?.getOrNull(1)
        val failureLog = File(
            desktopLog.absoluteFile.parentFile,
            "native-xfce-startup-failure.log"
        )
        val startupFailure = runCatching {
            failureLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        if (exitCode == null && !startupFailure.contains("NATIVE_XFCE_STARTUP_FAILED")) return

        val nativeLog = runCatching {
            nativeXfceLog?.takeIf { it.isFile }?.readText()?.takeLast(16_000)
        }.getOrNull().orEmpty()
        throw AssertionError(buildString {
            appendLine("Native XFCE desktop session exited before the regression check completed.")
            exitCode?.let { appendLine("NATIVE_XFCE_SESSION_EXIT_CODE=$it") }
            if (exitCode == "134") appendLine("Exit 134 indicates SIGABRT (signal 6).")
            if (startupFailure.isNotBlank()) {
                appendLine("Native XFCE startup failure marker:")
                appendLine(startupFailure.takeLast(4_000))
            }
            appendLine("Native XFCE process log:")
            appendLine(nativeLog.ifBlank { "(empty, missing, or unreadable)" })
            appendLine("Desktop wrapper log tail:")
            appendLine(wrapperLog.takeLast(12_000).ifBlank { "(empty or unavailable)" })
        })
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null,
        nativeXfceLog: File? = null
    ): String {
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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

    /**
     * Runs one bounded action on Android's main looper without waiting for global queue idleness.
     * Animated screens and the native X11 surface can keep frame callbacks scheduled indefinitely;
     * explicit callbacks still provide deterministic synchronization with the UI thread.
     */
    private fun runOnMain(
        operation: String,
        action: () -> Unit
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val handler = Handler(Looper.getMainLooper())
        check(handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }) { "Could not post '$operation' to Android's main looper." }
        if (!completed.await(5, TimeUnit.SECONDS)) {
            throw AssertionError(
                "Android's main looper did not process '$operation' within 5 seconds."
            )
        }
        failure.get()?.let { error ->
            throw AssertionError("Main-thread action '$operation' failed.", error)
        }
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
}pid"
                    done
                    echo NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1
                    cat /tmp/oreshnik-native-wm-check.txt
                    echo NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY
                """.trimIndent(), diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE session readiness evidence is incomplete: " + sessionCheck.take(5000),
                    sessionCheck.contains("NATIVE_XFCE_GDK_PIXBUF_CACHE_PROPAGATED_TO_GTK_PROCESSES=1") &&
                        sessionCheck.contains("NATIVE_XFCE_SESSION_PANEL_DESKTOP_AND_WM_READY"))

                val guiAppsCheck = runWorkspace(commandTool, """
                    set -eu
                    mkdir -p /tmp/oreshnik-native-desktop-smoke
                    printf 'Oreshnik native X11 editor smoke test\n' > /tmp/oreshnik-native-desktop-smoke/editor-test.txt
                    dbus-run-session -- sh -c '
                      set -eu
                      export DISPLAY=127.0.0.1:100
                      export XAUTHORITY=/root/.Xauthority
                      # WorkspaceCommandTool starts a separate PRoot process and D-Bus
                      # session, so propagate the verified Glycin-free cache to activated apps.
                      export GDK_PIXBUF_MODULE_FILE=/tmp/oreshnik-gdk-pixbuf-loaders.cache
                      dbus-update-activation-environment DISPLAY XAUTHORITY GDK_PIXBUF_MODULE_FILE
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
                """.trimIndent(), timeoutSeconds = 45, diagnosticLog = desktopLog, nativeXfceLog = File(ubuntu.rootfs, "root/.config/xfce4/native-xfce.log"))
                assertTrue("XFCE GUI windows did not render through the native Android X11 server: " +
                    guiAppsCheck.take(6500),
                    guiAppsCheck.contains("NATIVE_X11_THUNAR_MOUSEPAD_AND_TERMINAL_WINDOWS_OK"))
            } finally {
                desktopActivity?.let { activity ->
                    runCatching {
                        runOnMain("finish native X11 Activity") { activity.finish() }
                    }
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
        } finally {
            mainActivity?.let { activity ->
                runCatching {
                    runOnMain("finish MainActivity") { activity.finish() }
                }
            }
            instrumentation.removeMonitor(mainMonitor)
        }
    }

    private fun assertNativeDesktopSessionAlive(
        desktopLog: File,
        nativeXfceLog: File?
    ) {
        val wrapperLog = runCatching {
            desktopLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        val exitCode = Regex("(?m)^NATIVE_XFCE_SESSION_EXIT_CODE=(-?\\d+)\\s*$")
            .find(wrapperLog)?.groupValues?.getOrNull(1)
        val failureLog = File(
            desktopLog.absoluteFile.parentFile,
            "native-xfce-startup-failure.log"
        )
        val startupFailure = runCatching {
            failureLog.takeIf { it.isFile }?.readText().orEmpty()
        }.getOrDefault("")
        if (exitCode == null && !startupFailure.contains("NATIVE_XFCE_STARTUP_FAILED")) return

        val nativeLog = runCatching {
            nativeXfceLog?.takeIf { it.isFile }?.readText()?.takeLast(16_000)
        }.getOrNull().orEmpty()
        throw AssertionError(buildString {
            appendLine("Native XFCE desktop session exited before the regression check completed.")
            exitCode?.let { appendLine("NATIVE_XFCE_SESSION_EXIT_CODE=$it") }
            if (exitCode == "134") appendLine("Exit 134 indicates SIGABRT (signal 6).")
            if (startupFailure.isNotBlank()) {
                appendLine("Native XFCE startup failure marker:")
                appendLine(startupFailure.takeLast(4_000))
            }
            appendLine("Native XFCE process log:")
            appendLine(nativeLog.ifBlank { "(empty, missing, or unreadable)" })
            appendLine("Desktop wrapper log tail:")
            appendLine(wrapperLog.takeLast(12_000).ifBlank { "(empty or unavailable)" })
        })
    }

    private suspend fun runWorkspace(
        commandTool: WorkspaceCommandTool,
        script: String,
        timeoutSeconds: Long = 60,
        diagnosticLog: File? = null,
        nativeXfceLog: File? = null
    ): String {
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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
        diagnosticLog?.let { assertNativeDesktopSessionAlive(it, nativeXfceLog) }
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

    /**
     * Runs one bounded action on Android's main looper without waiting for global queue idleness.
     * Animated screens and the native X11 surface can keep frame callbacks scheduled indefinitely;
     * explicit callbacks still provide deterministic synchronization with the UI thread.
     */
    private fun runOnMain(
        operation: String,
        action: () -> Unit
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val handler = Handler(Looper.getMainLooper())
        check(handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }) { "Could not post '$operation' to Android's main looper." }
        if (!completed.await(5, TimeUnit.SECONDS)) {
            throw AssertionError(
                "Android's main looper did not process '$operation' within 5 seconds."
            )
        }
        failure.get()?.let { error ->
            throw AssertionError("Main-thread action '$operation' failed.", error)
        }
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
