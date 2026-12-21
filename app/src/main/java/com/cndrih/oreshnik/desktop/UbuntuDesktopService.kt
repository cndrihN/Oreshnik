package com.cndrih.oreshnik.desktop

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** Owns Ubuntu XFCE while the embedded X11 or XServer XSDL display is open. */
class UbuntuDesktopService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Shutdown is deliberately independent from the startup/reaper scope: stopSelf()
    // may trigger onDestroy while this coroutine is still delivering ACTION_STOPPED.
    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var shutdownJob: Job? = null
    private val lifecycleMutex = Mutex()
    @Volatile private var latestStartId = 0
    @Volatile private var shutdownRequested = false
    private var desktopProcess: Process? = null
    private var desktopProotProcessBuilder: ProcessBuilder? = null
    private var activeDisplayMode: String? = null
    private var activeNativeCookieHex: String? = null
    private var activeStartId: Int = 0

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Ubuntu desktop", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while the Ubuntu desktop session is running."
                    setShowBadge(false)
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_STOP) {
            stopDesktop(
                switchToXsdl = intent.getBooleanExtra(EXTRA_XSDL_HANDOFF, false),
                startId = startId
            )
            return START_NOT_STICKY
        }
        val requestedDisplayMode = intent?.getStringExtra(EXTRA_DISPLAY_MODE) ?: MODE_NATIVE_X11
        val nativeCookieHex = intent?.getStringExtra(EXTRA_X11_COOKIE_HEX)
        val validNativeCookie = nativeCookieHex != null && nativeCookieHex.matches(Regex("^[0-9a-fA-F]{32}$"))
        if (requestedDisplayMode !in setOf(MODE_NATIVE_X11, MODE_XSDL) ||
            (requestedDisplayMode == MODE_NATIVE_X11 && !validNativeCookie) ||
            (requestedDisplayMode == MODE_XSDL && nativeCookieHex != null)) {
            sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName)
                .putExtra(EXTRA_ERROR, "Invalid Ubuntu desktop display mode or X11 authorization data."))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val notificationIntent = if (requestedDisplayMode == MODE_XSDL) {
            packageManager.getLaunchIntentForPackage(XSDL_PACKAGE)
                ?: Intent(this, NativeX11DesktopActivity::class.java)
        } else {
            Intent(this, NativeX11DesktopActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Ubuntu desktop is running")
            .setContentText("Tap to return to the Ubuntu desktop.")
            .setContentIntent(PendingIntent.getActivity(
                this, NOTIFICATION_ID, notificationIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Stop desktop", PendingIntent.getService(
                this, NOTIFICATION_ID + 1, Intent(this, UbuntuDesktopService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ))
            .build()
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> startForeground(NOTIFICATION_ID, notification)
        }

        scope.launch {
                lifecycleMutex.withLock {
                    // Ignore a queued start superseded by a newer service command.
                    if (startId != latestStartId) return@withLock
                    // Reset after acquiring the lifecycle lock. If an older stop is
                    // currently running, it must finish before this newer start begins.
                    shutdownRequested = false
                    if (desktopProcess?.isAlive == true) {
                        activeStartId = startId
                        if (activeDisplayMode == requestedDisplayMode && activeNativeCookieHex == nativeCookieHex) {
                            // A recreated Activity may attach to the already-running XFCE session.
                            // Re-send READY so the new receiver cannot remain stuck on its spinner.
                            sendBroadcast(Intent(ACTION_READY).setPackage(packageName))
                            return@withLock
                        }
                        sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName)
                            .putExtra(EXTRA_ERROR, "A different Ubuntu desktop display session is already running. Close it before switching display modes."))
                        return@withLock
                    }
                    runCatching {
                    val manager = UbuntuRuntimeManager(applicationContext)
                    check(manager.isInstalled()) {
                        "Ubuntu is not ready yet. Complete Ubuntu runtime setup in Oreshnik Settings first."
                    }

                    if (requestedDisplayMode == MODE_XSDL) {
                        var xsdlReady = false
                        for (attempt in 0 until 240) {
                            xsdlReady = runCatching {
                                Socket().use { socket ->
                                    socket.connect(InetSocketAddress("127.0.0.1", XSDL_PORT), 350)
                                }
                                true
                            }.getOrDefault(false)
                            if (xsdlReady) break
                            delay(500)
                        }
                        check(xsdlReady) {
                            "XServer XSDL did not open its local X11 display on 127.0.0.1:$XSDL_PORT within 120 seconds. Keep XSDL open and try again."
                        }
                    }
                    val script = when (requestedDisplayMode) {
                        MODE_NATIVE_X11 -> buildNativeX11Script(nativeCookieHex!!)
                        MODE_XSDL -> buildXsdlScript()
                        else -> error("Unsupported Ubuntu desktop display mode.")
                    }

                    activeDisplayMode = requestedDisplayMode
                    activeNativeCookieHex = nativeCookieHex
                    val workspace = WorkspaceFolderAccess(applicationContext).root
                    val args = manager.commandArguments("bash", listOf("-c", script), workspace)
                    val desktopBuilder = ProcessBuilder(listOf(manager.prootExecutable().absolutePath) + args)
                        .redirectErrorStream(true)
                        .redirectOutput(File(manager.persistentLogDirectory, "desktop-session.log"))
                        .also(manager::configureProot)
                    desktopProotProcessBuilder = desktopBuilder
                    desktopProcess = desktopBuilder.start()
                    activeStartId = startId
                    setSessionActive(true)
                    var ready = false
                    val desktopLog = File(manager.persistentLogDirectory, "desktop-session.log")
                    for (attempt in 0 until 120) {
                        if (desktopProcess?.isAlive != true) {
                            val details = desktopLog.takeIf { it.isFile }?.readText()?.takeLast(5000).orEmpty()
                            error("Ubuntu desktop process exited. Desktop log: $details")
                        }
                        val readyMarker = if (requestedDisplayMode == MODE_NATIVE_X11) {
                            "NATIVE_X11_XFCE_READY"
                        } else {
                            "XSDL_XFCE_READY"
                        }
                        ready = desktopLog.isFile && runCatching {
                            desktopLog.readText().contains(readyMarker)
                        }.getOrDefault(false)
                        if (ready) break
                        delay(500)
                    }
                    check(ready) {
                        if (requestedDisplayMode == MODE_NATIVE_X11) {
                            "The embedded Android X11 display did not finish starting XFCE on 127.0.0.1:100."
                        } else {
                            "XFCE did not finish starting on XServer XSDL display 127.0.0.1:0."
                        }
                    }
                    sendBroadcast(Intent(ACTION_READY).setPackage(packageName))
                    AppFileLogger.info(
                        "UbuntuDesktop",
                        if (requestedDisplayMode == MODE_NATIVE_X11) {
                            "XFCE desktop is ready on the embedded Android X11 display."
                        } else {
                            "XFCE desktop is ready on XServer XSDL at 127.0.0.1:0."
                        }
                    )

                    // Reap the owner process if XFCE closes or the external XSDL display
                    // disappears. Do not leave a foreground notification for a dead session.
                    val managedProcess = desktopProcess
                    if (managedProcess != null) {
                        scope.launch {
                            val exitCode = runCatching { managedProcess.waitFor() }.getOrDefault(-1)
                            lifecycleMutex.withLock {
                                if (desktopProcess !== managedProcess) return@withLock
                                val desktopLog = File(
                                    UbuntuRuntimeManager(applicationContext).persistentLogDirectory,
                                    "desktop-session.log"
                                )
                                val desktopDiagnostics = runCatching {
                                    desktopLog.takeIf { it.isFile }?.readText()?.takeLast(9_000)
                                }.getOrNull().orEmpty()
                                if (exitCode == 0) {
                                    AppFileLogger.info(
                                        "UbuntuDesktop",
                                        "Ubuntu desktop process exited with code 0."
                                    )
                                } else {
                                    AppFileLogger.error(
                                        "UbuntuDesktop",
                                        "Ubuntu desktop process exited with code $exitCode. Desktop diagnostics:\n$desktopDiagnostics"
                                    )
                                }
                                desktopProcess = null
                                cleanupDesktopProotTempDirectory()
                                activeDisplayMode = null
                                activeNativeCookieHex = null
                                setSessionActive(false)
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                // Deliver the completion signal before asking Android to
                                // destroy this Service instance.
                                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
                                shutdownRequested = true
                                // Use the latest accepted start ID for this process. Android
                                // will ignore stopSelf(oldStartId) if a newer start arrived.
                                stopSelf(activeStartId)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to start Ubuntu desktop", error)
                    sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName).putExtra(EXTRA_ERROR, error.message))
                    stopDesktop(startId = startId)
                    }
                }
            }
        return START_NOT_STICKY
    }

    private fun buildNativeX11Script(cookieHex: String): String = """
        set -eu
        # Ubuntu 26.04 ships Glycin 2.1.x; GLYCIN_DISABLE_SANDBOX is not
        # implemented in that release (it was added in 2.2 development). PRoot
        # cannot create Glycin's nested bubblewrap sandbox. Build a private
        # GdkPixbuf loader cache that excludes only Glycin and retains the
        # distro's legacy SVG/librsvg loader for desktop icon assets.
        mkdir -p /root/.cache/oreshnik
        PIXBUF_SYSTEM_CACHE="$(find /usr/lib -type f -path '*/gdk-pixbuf-2.0/2.10.0/loaders.cache' -print -quit)"
        if [ -z "${'        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
        DISPLAY_COOKIE_HEX='__COOKIE_HEX__' python3 - <<'PY'
        import hashlib
        import os
        import socket
        import struct

        cookie = bytes.fromhex(os.environ["DISPLAY_COOKIE_HEX"])
        if len(cookie) != 16:
            raise SystemExit("X11 authorization cookie must be exactly 16 bytes")

        records = (
            (0, socket.inet_aton("127.0.0.1"), b"100"),
            (65535, b"", b"100"),
        )
        with open("/root/.Xauthority", "wb") as authority:
            for family, address, number in records:
                fields = (address, number, b"MIT-MAGIC-COOKIE-1", cookie)
                authority.write(struct.pack(">H", family))
                for value in fields:
                    authority.write(struct.pack(">H", len(value)))
                    authority.write(value)
        os.chmod("/root/.Xauthority", 0o600)
        print("XAUTHORITY_COOKIE_SHA256=" + hashlib.sha256(cookie).hexdigest())
        print("XAUTHORITY_RECORDS=FamilyInternet,FamilyWild")
        PY
        export DISPLAY=127.0.0.1:100
        export XAUTHORITY=/root/.Xauthority
        xdpyinfo -display "${'$'}DISPLAY" >/tmp/oreshnik-x11-authenticated-startup.txt 2>&1 || {
          echo "Embedded X11 authorization failed before XFCE launch." >&2
          cat /tmp/oreshnik-x11-authenticated-startup.txt >&2
          exit 72
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- env DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
          xfce4-session > /root/.config/xfce4/native-xfce.log 2>&1 &
        XFCE_PID=${'$'}!
        XFCE_READY=0
        for attempt in ${'$'}(seq 1 120); do
          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before native X11 became ready.' >&2
            tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or authenticated native X11 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        native_wm_ready() {
          DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
            xprop -display 127.0.0.1:100 -root _NET_SUPPORTING_WM_CHECK \
            >/tmp/oreshnik-native-wm-check.txt 2>&1 &&
            grep -q 'window id #' /tmp/oreshnik-native-wm-check.txt
        }
        if ! native_wm_ready; then
          echo 'XFCE session is missing EWMH window-manager registration; replacing xfwm4.'
          DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority xfwm4 --replace --daemon >>/root/.config/xfce4/native-xfce.log 2>&1 || true
        fi
        WM_READY=0
        for attempt in ${'$'}(seq 1 40); do
          if native_wm_ready; then
            WM_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}WM_READY" -ne 1 ]; then
          echo 'xfwm4 did not register _NET_SUPPORTING_WM_CHECK for native display.' >&2
          cat /tmp/oreshnik-native-wm-check.txt >&2 || true
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          pgrep -a -x xfwm4 >&2 || true
          ps -ef >&2 || true
          exit 78
        fi
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo NATIVE_X11_XFCE_READY
        if wait "${'$'}XFCE_PID"; then
          XFCE_EXIT_CODE=0
        else
          XFCE_EXIT_CODE=${'$'}?
        fi
        echo "NATIVE_XFCE_SESSION_EXIT_CODE=${'$'}XFCE_EXIT_CODE" >&2
        find /usr/share/glycin-loaders -type f -name 'glycin-svg.conf.oreshnik-disabled' -exec sh -c 'mv "${'$'}1" "${'$'}{1%.oreshnik-disabled}"' _ {} \; 2>/dev/null || true
        echo "NATIVE_XFCE_SESSION_DIAGNOSTICS_BEGIN" >&2
        tail -n 180 /root/.config/xfce4/native-xfce.log >&2 || true
        ps -ef >&2 || true
        echo "NATIVE_XFCE_SESSION_DIAGNOSTICS_END" >&2
        exit "${'$'}XFCE_EXIT_CODE"
    """.trimIndent().replace("__COOKIE_HEX__", cookieHex)

    /** Start XFCE against the standalone XServer XSDL app's native X11 display. */
    private fun buildXsdlScript(): String = """
        set -eu
        # Avoid glycin's nested bwrap SVG loader (see buildNativeX11Script).
        export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
        export DISPLAY=127.0.0.1:0
        unset XAUTHORITY
        # XSDL's default startup splash runs xhost +. Wait for it, then lock X11 to loopback.
        XHOST_RESET_SEEN=0
        for attempt in ${'$'}(seq 1 60); do
          XHOST_OUTPUT="${'$'}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          if printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled' &&
             printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1'; then
            XHOST_RESET_SEEN=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XHOST_RESET_SEEN" -ne 1 ]; then
          echo 'XServer XSDL did not complete its initial X11 startup access-control step.' >&2
          exit 76
        fi
        xhost - +127.0.0.1
        XHOST_OUTPUT="${'$'}(xhost)"
        printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
        printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 77
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- env DISPLAY=127.0.0.1:0 \
          xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'$'}!
        XFCE_READY=0
        for attempt in ${'$'}(seq 1 120); do
          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        xsdl_wm_ready() {
          DISPLAY=127.0.0.1:0 \
            xprop -display 127.0.0.1:0 -root _NET_SUPPORTING_WM_CHECK \
            >/tmp/oreshnik-xsdl-wm-check.txt 2>&1 &&
            grep -q 'window id #' /tmp/oreshnik-xsdl-wm-check.txt
        }
        if ! xsdl_wm_ready; then
          echo 'XFCE session is missing EWMH window-manager registration; replacing xfwm4.'
          DISPLAY=127.0.0.1:0 xfwm4 --replace --daemon >>/root/.config/xfce4/xsdl-xfce.log 2>&1 || true
        fi
        WM_READY=0
        for attempt in ${'$'}(seq 1 40); do
          if xsdl_wm_ready; then
            WM_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}WM_READY" -ne 1 ]; then
          echo 'xfwm4 did not register _NET_SUPPORTING_WM_CHECK for xsdl display.' >&2
          cat /tmp/oreshnik-xsdl-wm-check.txt >&2 || true
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          pgrep -a -x xfwm4 >&2 || true
          ps -ef >&2 || true
          exit 78
        fi
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        while kill -0 "${'$'}XFCE_PID" 2>/dev/null; do
          xhost - +127.0.0.1 || exit 77
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop(switchToXsdl: Boolean = false, startId: Int? = null) {
        shutdownRequested = true
        val stopJob = shutdownScope.launch {
            lifecycleMutex.withLock {
                // A newer start supersedes this stop if it arrived before cleanup began.
                if (startId != null && startId != latestStartId) return@withLock
                runCatching {
                    val manager = UbuntuRuntimeManager(applicationContext)
                    if (manager.isInstalled()) {
                        val stopScript = """
                            find /usr/share/glycin-loaders -type f -name 'glycin-svg.conf.oreshnik-disabled' -exec sh -c 'mv "${'$'}1" "${'$'}{1%.oreshnik-disabled}"' _ {} \; 2>/dev/null || true
                            pkill -TERM -x xfce4-session 2>/dev/null || true
                            pkill -TERM -x xfce4-panel 2>/dev/null || true
                            pkill -TERM -x xfdesktop 2>/dev/null || true
                            pkill -TERM -x xfwm4 2>/dev/null || true
                            pkill -TERM -x xfsettingsd 2>/dev/null || true
                            pkill -TERM -x xfconfd 2>/dev/null || true
                            pkill -TERM -x xfce4-notifyd 2>/dev/null || true
                        """.trimIndent()
                        val workspace = WorkspaceFolderAccess(applicationContext).root
                        val args = manager.commandArguments("bash", listOf("-c", stopScript), workspace)
                        val stopBuilder = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot)
                        try {
                            val stopProcess = stopBuilder.start()
                            if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                                stopProcess.destroy()
                                if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                    stopProcess.destroyForcibly()
                                    stopProcess.waitFor(1, TimeUnit.SECONDS)
                                }
                            }
                        } finally {
                            manager.cleanupProotTempDirectory(stopBuilder)
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.let { process ->
                    if (process.isAlive) process.destroy()
                    if (process.isAlive && !process.waitFor(750, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(750, TimeUnit.MILLISECONDS)
                    }
                }
                desktopProcess = null
                cleanupDesktopProotTempDirectory()
                activeDisplayMode = null
                activeNativeCookieHex = null
                setSessionActive(false)

                if (switchToXsdl) {
                    statePreferences().edit().putBoolean(KEY_PENDING_XSDL_HANDOFF, true).commit()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (switchToXsdl) postXsdlHandoffNotification()

                // Store the hand-off before the broadcast and broadcast before stopSelf.
                // A recreated Activity can recover from the preference if it missed this event.
                sendBroadcast(
                    Intent(ACTION_STOPPED)
                        .setPackage(packageName)
                        .putExtra(EXTRA_XSDL_HANDOFF, switchToXsdl)
                )
                if (startId != null) stopSelf(startId) else stopSelf()
            }
        }
        shutdownJob = stopJob
        stopJob.invokeOnCompletion {
            if (shutdownJob === stopJob) shutdownJob = null
        }
    }

    private fun cleanupDesktopProotTempDirectory() {
        val builder = desktopProotProcessBuilder ?: return
        desktopProotProcessBuilder = null
        runCatching {
            UbuntuRuntimeManager(applicationContext).cleanupProotTempDirectory(builder)
        }.onFailure {
            AppFileLogger.warn("UbuntuDesktop", "Unable to clean desktop PRoot scratch directory: ${it.message}")
        }
    }

    private fun postXsdlHandoffNotification() {
        val openActivity = Intent(this, NativeX11DesktopActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        val pendingIntent = PendingIntent.getActivity(
            this,
            HANDOFF_NOTIFICATION_ID,
            openActivity,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Continue Ubuntu desktop switch")
            .setContentText("Tap to open XServer XSDL and continue the desktop session.")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(HANDOFF_NOTIFICATION_ID, notification)
    }

    private fun statePreferences() =
        getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)

    private fun setSessionActive(active: Boolean) {
        statePreferences().edit().putBoolean(KEY_SESSION_ACTIVE, active).apply()
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        stopDesktop(startId = startId)
    }

    override fun onDestroy() {
        if (!shutdownRequested) {
            shutdownJob?.cancel()
            desktopProcess?.let { process ->
                if (process.isAlive) process.destroy()
                if (process.isAlive && !runCatching {
                        process.waitFor(750, TimeUnit.MILLISECONDS)
                    }.getOrDefault(false)) {
                    process.destroyForcibly()
                }
            }
            desktopProcess = null
            cleanupDesktopProotTempDirectory()
            setSessionActive(false)
        }
        scope.cancel()
        // Do not cancel shutdownScope here. stopDesktop() owns its completion and
        // broadcasts ACTION_STOPPED before stopSelf() causes this callback.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_XSDL_HANDOFF = "switch_to_xsdl"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202
        private const val HANDOFF_NOTIFICATION_ID = NOTIFICATION_ID + 2
        private const val STATE_PREFERENCES = "ubuntu_desktop_service_state"
        private const val KEY_SESSION_ACTIVE = "session_active"
        private const val KEY_PENDING_XSDL_HANDOFF = "pending_xsdl_handoff"

        fun startNativeX11(context: Context, cookieHex: String) {
            require(cookieHex.matches(Regex("^[0-9a-fA-F]{32}$"))) {
                "Native X11 authorization cookie must be 128 bits."
            }
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
                    .putExtra(EXTRA_DISPLAY_MODE, MODE_NATIVE_X11)
                    .putExtra(EXTRA_X11_COOKIE_HEX, cookieHex)
            )
        }

        fun startXsdl(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
                    .putExtra(EXTRA_DISPLAY_MODE, MODE_XSDL)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }

        fun stopForXsdl(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java)
                    .setAction(ACTION_STOP)
                    .putExtra(EXTRA_XSDL_HANDOFF, true)
            )
        }

        fun isSessionActive(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_SESSION_ACTIVE, false)

        fun hasPendingXsdlHandoff(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_PENDING_XSDL_HANDOFF, false)

        fun clearPendingXsdlHandoff(context: Context) {
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PENDING_XSDL_HANDOFF, false).apply()
            context.applicationContext.getSystemService(NotificationManager::class.java)
                .cancel(HANDOFF_NOTIFICATION_ID)
        }
    }
}
}PIXBUF_SYSTEM_CACHE" ] || [ ! -s "${'        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
        DISPLAY_COOKIE_HEX='__COOKIE_HEX__' python3 - <<'PY'
        import hashlib
        import os
        import socket
        import struct

        cookie = bytes.fromhex(os.environ["DISPLAY_COOKIE_HEX"])
        if len(cookie) != 16:
            raise SystemExit("X11 authorization cookie must be exactly 16 bytes")

        records = (
            (0, socket.inet_aton("127.0.0.1"), b"100"),
            (65535, b"", b"100"),
        )
        with open("/root/.Xauthority", "wb") as authority:
            for family, address, number in records:
                fields = (address, number, b"MIT-MAGIC-COOKIE-1", cookie)
                authority.write(struct.pack(">H", family))
                for value in fields:
                    authority.write(struct.pack(">H", len(value)))
                    authority.write(value)
        os.chmod("/root/.Xauthority", 0o600)
        print("XAUTHORITY_COOKIE_SHA256=" + hashlib.sha256(cookie).hexdigest())
        print("XAUTHORITY_RECORDS=FamilyInternet,FamilyWild")
        PY
        export DISPLAY=127.0.0.1:100
        export XAUTHORITY=/root/.Xauthority
        xdpyinfo -display "${'$'}DISPLAY" >/tmp/oreshnik-x11-authenticated-startup.txt 2>&1 || {
          echo "Embedded X11 authorization failed before XFCE launch." >&2
          cat /tmp/oreshnik-x11-authenticated-startup.txt >&2
          exit 72
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- env DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
          xfce4-session > /root/.config/xfce4/native-xfce.log 2>&1 &
        XFCE_PID=${'$'}!
        XFCE_READY=0
        for attempt in ${'$'}(seq 1 120); do
          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before native X11 became ready.' >&2
            tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or authenticated native X11 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        native_wm_ready() {
          DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
            xprop -display 127.0.0.1:100 -root _NET_SUPPORTING_WM_CHECK \
            >/tmp/oreshnik-native-wm-check.txt 2>&1 &&
            grep -q 'window id #' /tmp/oreshnik-native-wm-check.txt
        }
        if ! native_wm_ready; then
          echo 'XFCE session is missing EWMH window-manager registration; replacing xfwm4.'
          DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority xfwm4 --replace --daemon >>/root/.config/xfce4/native-xfce.log 2>&1 || true
        fi
        WM_READY=0
        for attempt in ${'$'}(seq 1 40); do
          if native_wm_ready; then
            WM_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}WM_READY" -ne 1 ]; then
          echo 'xfwm4 did not register _NET_SUPPORTING_WM_CHECK for native display.' >&2
          cat /tmp/oreshnik-native-wm-check.txt >&2 || true
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          pgrep -a -x xfwm4 >&2 || true
          ps -ef >&2 || true
          exit 78
        fi
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo NATIVE_X11_XFCE_READY
        if wait "${'$'}XFCE_PID"; then
          XFCE_EXIT_CODE=0
        else
          XFCE_EXIT_CODE=${'$'}?
        fi
        echo "NATIVE_XFCE_SESSION_EXIT_CODE=${'$'}XFCE_EXIT_CODE" >&2
        echo "NATIVE_XFCE_SESSION_DIAGNOSTICS_BEGIN" >&2
        tail -n 180 /root/.config/xfce4/native-xfce.log >&2 || true
        ps -ef >&2 || true
        echo "NATIVE_XFCE_SESSION_DIAGNOSTICS_END" >&2
        exit "${'$'}XFCE_EXIT_CODE"
    """.trimIndent().replace("__COOKIE_HEX__", cookieHex)

    /** Start XFCE against the standalone XServer XSDL app's native X11 display. */
    private fun buildXsdlScript(): String = """
        set -eu
        # Avoid glycin's nested bwrap SVG loader (see buildNativeX11Script).
        export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
        export DISPLAY=127.0.0.1:0
        unset XAUTHORITY
        # XSDL's default startup splash runs xhost +. Wait for it, then lock X11 to loopback.
        XHOST_RESET_SEEN=0
        for attempt in ${'$'}(seq 1 60); do
          XHOST_OUTPUT="${'$'}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          if printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled' &&
             printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1'; then
            XHOST_RESET_SEEN=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XHOST_RESET_SEEN" -ne 1 ]; then
          echo 'XServer XSDL did not complete its initial X11 startup access-control step.' >&2
          exit 76
        fi
        xhost - +127.0.0.1
        XHOST_OUTPUT="${'$'}(xhost)"
        printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
        printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 77
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- env DISPLAY=127.0.0.1:0 \
          xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'$'}!
        XFCE_READY=0
        for attempt in ${'$'}(seq 1 120); do
          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        xsdl_wm_ready() {
          DISPLAY=127.0.0.1:0 \
            xprop -display 127.0.0.1:0 -root _NET_SUPPORTING_WM_CHECK \
            >/tmp/oreshnik-xsdl-wm-check.txt 2>&1 &&
            grep -q 'window id #' /tmp/oreshnik-xsdl-wm-check.txt
        }
        if ! xsdl_wm_ready; then
          echo 'XFCE session is missing EWMH window-manager registration; replacing xfwm4.'
          DISPLAY=127.0.0.1:0 xfwm4 --replace --daemon >>/root/.config/xfce4/xsdl-xfce.log 2>&1 || true
        fi
        WM_READY=0
        for attempt in ${'$'}(seq 1 40); do
          if xsdl_wm_ready; then
            WM_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}WM_READY" -ne 1 ]; then
          echo 'xfwm4 did not register _NET_SUPPORTING_WM_CHECK for xsdl display.' >&2
          cat /tmp/oreshnik-xsdl-wm-check.txt >&2 || true
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          pgrep -a -x xfwm4 >&2 || true
          ps -ef >&2 || true
          exit 78
        fi
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        while kill -0 "${'$'}XFCE_PID" 2>/dev/null; do
          xhost - +127.0.0.1 || exit 77
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop(switchToXsdl: Boolean = false, startId: Int? = null) {
        shutdownRequested = true
        val stopJob = shutdownScope.launch {
            lifecycleMutex.withLock {
                // A newer start supersedes this stop if it arrived before cleanup began.
                if (startId != null && startId != latestStartId) return@withLock
                runCatching {
                    val manager = UbuntuRuntimeManager(applicationContext)
                    if (manager.isInstalled()) {
                        val stopScript = """
                            pkill -TERM -x xfce4-session 2>/dev/null || true
                            pkill -TERM -x xfce4-panel 2>/dev/null || true
                            pkill -TERM -x xfdesktop 2>/dev/null || true
                            pkill -TERM -x xfwm4 2>/dev/null || true
                            pkill -TERM -x xfsettingsd 2>/dev/null || true
                            pkill -TERM -x xfconfd 2>/dev/null || true
                            pkill -TERM -x xfce4-notifyd 2>/dev/null || true
                        """.trimIndent()
                        val workspace = WorkspaceFolderAccess(applicationContext).root
                        val args = manager.commandArguments("bash", listOf("-c", stopScript), workspace)
                        val stopBuilder = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot)
                        try {
                            val stopProcess = stopBuilder.start()
                            if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                                stopProcess.destroy()
                                if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                    stopProcess.destroyForcibly()
                                    stopProcess.waitFor(1, TimeUnit.SECONDS)
                                }
                            }
                        } finally {
                            manager.cleanupProotTempDirectory(stopBuilder)
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.let { process ->
                    if (process.isAlive) process.destroy()
                    if (process.isAlive && !process.waitFor(750, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(750, TimeUnit.MILLISECONDS)
                    }
                }
                desktopProcess = null
                cleanupDesktopProotTempDirectory()
                activeDisplayMode = null
                activeNativeCookieHex = null
                setSessionActive(false)

                if (switchToXsdl) {
                    statePreferences().edit().putBoolean(KEY_PENDING_XSDL_HANDOFF, true).commit()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (switchToXsdl) postXsdlHandoffNotification()

                // Store the hand-off before the broadcast and broadcast before stopSelf.
                // A recreated Activity can recover from the preference if it missed this event.
                sendBroadcast(
                    Intent(ACTION_STOPPED)
                        .setPackage(packageName)
                        .putExtra(EXTRA_XSDL_HANDOFF, switchToXsdl)
                )
                if (startId != null) stopSelf(startId) else stopSelf()
            }
        }
        shutdownJob = stopJob
        stopJob.invokeOnCompletion {
            if (shutdownJob === stopJob) shutdownJob = null
        }
    }

    private fun cleanupDesktopProotTempDirectory() {
        val builder = desktopProotProcessBuilder ?: return
        desktopProotProcessBuilder = null
        runCatching {
            UbuntuRuntimeManager(applicationContext).cleanupProotTempDirectory(builder)
        }.onFailure {
            AppFileLogger.warn("UbuntuDesktop", "Unable to clean desktop PRoot scratch directory: ${it.message}")
        }
    }

    private fun postXsdlHandoffNotification() {
        val openActivity = Intent(this, NativeX11DesktopActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        val pendingIntent = PendingIntent.getActivity(
            this,
            HANDOFF_NOTIFICATION_ID,
            openActivity,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Continue Ubuntu desktop switch")
            .setContentText("Tap to open XServer XSDL and continue the desktop session.")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(HANDOFF_NOTIFICATION_ID, notification)
    }

    private fun statePreferences() =
        getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)

    private fun setSessionActive(active: Boolean) {
        statePreferences().edit().putBoolean(KEY_SESSION_ACTIVE, active).apply()
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        stopDesktop(startId = startId)
    }

    override fun onDestroy() {
        if (!shutdownRequested) {
            shutdownJob?.cancel()
            desktopProcess?.let { process ->
                if (process.isAlive) process.destroy()
                if (process.isAlive && !runCatching {
                        process.waitFor(750, TimeUnit.MILLISECONDS)
                    }.getOrDefault(false)) {
                    process.destroyForcibly()
                }
            }
            desktopProcess = null
            cleanupDesktopProotTempDirectory()
            setSessionActive(false)
        }
        scope.cancel()
        // Do not cancel shutdownScope here. stopDesktop() owns its completion and
        // broadcasts ACTION_STOPPED before stopSelf() causes this callback.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_XSDL_HANDOFF = "switch_to_xsdl"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202
        private const val HANDOFF_NOTIFICATION_ID = NOTIFICATION_ID + 2
        private const val STATE_PREFERENCES = "ubuntu_desktop_service_state"
        private const val KEY_SESSION_ACTIVE = "session_active"
        private const val KEY_PENDING_XSDL_HANDOFF = "pending_xsdl_handoff"

        fun startNativeX11(context: Context, cookieHex: String) {
            require(cookieHex.matches(Regex("^[0-9a-fA-F]{32}$"))) {
                "Native X11 authorization cookie must be 128 bits."
            }
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
                    .putExtra(EXTRA_DISPLAY_MODE, MODE_NATIVE_X11)
                    .putExtra(EXTRA_X11_COOKIE_HEX, cookieHex)
            )
        }

        fun startXsdl(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
                    .putExtra(EXTRA_DISPLAY_MODE, MODE_XSDL)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }

        fun stopForXsdl(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java)
                    .setAction(ACTION_STOP)
                    .putExtra(EXTRA_XSDL_HANDOFF, true)
            )
        }

        fun isSessionActive(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_SESSION_ACTIVE, false)

        fun hasPendingXsdlHandoff(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_PENDING_XSDL_HANDOFF, false)

        fun clearPendingXsdlHandoff(context: Context) {
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PENDING_XSDL_HANDOFF, false).apply()
            context.applicationContext.getSystemService(NotificationManager::class.java)
                .cancel(HANDOFF_NOTIFICATION_ID)
        }
    }
}
}PIXBUF_SYSTEM_CACHE" ]; then
          echo 'Unable to locate the system GdkPixbuf loaders.cache.' >&2
          exit 79
        fi
        python3 - "${'        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
        DISPLAY_COOKIE_HEX='__COOKIE_HEX__' python3 - <<'PY'
        import hashlib
        import os
        import socket
        import struct

        cookie = bytes.fromhex(os.environ["DISPLAY_COOKIE_HEX"])
        if len(cookie) != 16:
            raise SystemExit("X11 authorization cookie must be exactly 16 bytes")

        records = (
            (0, socket.inet_aton("127.0.0.1"), b"100"),
            (65535, b"", b"100"),
        )
        with open("/root/.Xauthority", "wb") as authority:
            for family, address, number in records:
                fields = (address, number, b"MIT-MAGIC-COOKIE-1", cookie)
                authority.write(struct.pack(">H", family))
                for value in fields:
                    authority.write(struct.pack(">H", len(value)))
                    authority.write(value)
        os.chmod("/root/.Xauthority", 0o600)
        print("XAUTHORITY_COOKIE_SHA256=" + hashlib.sha256(cookie).hexdigest())
        print("XAUTHORITY_RECORDS=FamilyInternet,FamilyWild")
        PY
        export DISPLAY=127.0.0.1:100
        export XAUTHORITY=/root/.Xauthority
        xdpyinfo -display "${'$'}DISPLAY" >/tmp/oreshnik-x11-authenticated-startup.txt 2>&1 || {
          echo "Embedded X11 authorization failed before XFCE launch." >&2
          cat /tmp/oreshnik-x11-authenticated-startup.txt >&2
          exit 72
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- env DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
          xfce4-session > /root/.config/xfce4/native-xfce.log 2>&1 &
        XFCE_PID=${'$'}!
        XFCE_READY=0
        for attempt in ${'$'}(seq 1 120); do
          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before native X11 became ready.' >&2
            tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or authenticated native X11 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        native_wm_ready() {
          DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
            xprop -display 127.0.0.1:100 -root _NET_SUPPORTING_WM_CHECK \
            >/tmp/oreshnik-native-wm-check.txt 2>&1 &&
            grep -q 'window id #' /tmp/oreshnik-native-wm-check.txt
        }
        if ! native_wm_ready; then
          echo 'XFCE session is missing EWMH window-manager registration; replacing xfwm4.'
          DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority xfwm4 --replace --daemon >>/root/.config/xfce4/native-xfce.log 2>&1 || true
        fi
        WM_READY=0
        for attempt in ${'$'}(seq 1 40); do
          if native_wm_ready; then
            WM_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}WM_READY" -ne 1 ]; then
          echo 'xfwm4 did not register _NET_SUPPORTING_WM_CHECK for native display.' >&2
          cat /tmp/oreshnik-native-wm-check.txt >&2 || true
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          pgrep -a -x xfwm4 >&2 || true
          ps -ef >&2 || true
          exit 78
        fi
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo NATIVE_X11_XFCE_READY
        if wait "${'$'}XFCE_PID"; then
          XFCE_EXIT_CODE=0
        else
          XFCE_EXIT_CODE=${'$'}?
        fi
        echo "NATIVE_XFCE_SESSION_EXIT_CODE=${'$'}XFCE_EXIT_CODE" >&2
        echo "NATIVE_XFCE_SESSION_DIAGNOSTICS_BEGIN" >&2
        tail -n 180 /root/.config/xfce4/native-xfce.log >&2 || true
        ps -ef >&2 || true
        echo "NATIVE_XFCE_SESSION_DIAGNOSTICS_END" >&2
        exit "${'$'}XFCE_EXIT_CODE"
    """.trimIndent().replace("__COOKIE_HEX__", cookieHex)

    /** Start XFCE against the standalone XServer XSDL app's native X11 display. */
    private fun buildXsdlScript(): String = """
        set -eu
        # Avoid glycin's nested bwrap SVG loader (see buildNativeX11Script).
        export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
        export DISPLAY=127.0.0.1:0
        unset XAUTHORITY
        # XSDL's default startup splash runs xhost +. Wait for it, then lock X11 to loopback.
        XHOST_RESET_SEEN=0
        for attempt in ${'$'}(seq 1 60); do
          XHOST_OUTPUT="${'$'}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          if printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled' &&
             printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1'; then
            XHOST_RESET_SEEN=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XHOST_RESET_SEEN" -ne 1 ]; then
          echo 'XServer XSDL did not complete its initial X11 startup access-control step.' >&2
          exit 76
        fi
        xhost - +127.0.0.1
        XHOST_OUTPUT="${'$'}(xhost)"
        printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
        printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 77
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- env DISPLAY=127.0.0.1:0 \
          xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'$'}!
        XFCE_READY=0
        for attempt in ${'$'}(seq 1 120); do
          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        xsdl_wm_ready() {
          DISPLAY=127.0.0.1:0 \
            xprop -display 127.0.0.1:0 -root _NET_SUPPORTING_WM_CHECK \
            >/tmp/oreshnik-xsdl-wm-check.txt 2>&1 &&
            grep -q 'window id #' /tmp/oreshnik-xsdl-wm-check.txt
        }
        if ! xsdl_wm_ready; then
          echo 'XFCE session is missing EWMH window-manager registration; replacing xfwm4.'
          DISPLAY=127.0.0.1:0 xfwm4 --replace --daemon >>/root/.config/xfce4/xsdl-xfce.log 2>&1 || true
        fi
        WM_READY=0
        for attempt in ${'$'}(seq 1 40); do
          if xsdl_wm_ready; then
            WM_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}WM_READY" -ne 1 ]; then
          echo 'xfwm4 did not register _NET_SUPPORTING_WM_CHECK for xsdl display.' >&2
          cat /tmp/oreshnik-xsdl-wm-check.txt >&2 || true
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          pgrep -a -x xfwm4 >&2 || true
          ps -ef >&2 || true
          exit 78
        fi
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        while kill -0 "${'$'}XFCE_PID" 2>/dev/null; do
          xhost - +127.0.0.1 || exit 77
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop(switchToXsdl: Boolean = false, startId: Int? = null) {
        shutdownRequested = true
        val stopJob = shutdownScope.launch {
            lifecycleMutex.withLock {
                // A newer start supersedes this stop if it arrived before cleanup began.
                if (startId != null && startId != latestStartId) return@withLock
                runCatching {
                    val manager = UbuntuRuntimeManager(applicationContext)
                    if (manager.isInstalled()) {
                        val stopScript = """
                            pkill -TERM -x xfce4-session 2>/dev/null || true
                            pkill -TERM -x xfce4-panel 2>/dev/null || true
                            pkill -TERM -x xfdesktop 2>/dev/null || true
                            pkill -TERM -x xfwm4 2>/dev/null || true
                            pkill -TERM -x xfsettingsd 2>/dev/null || true
                            pkill -TERM -x xfconfd 2>/dev/null || true
                            pkill -TERM -x xfce4-notifyd 2>/dev/null || true
                        """.trimIndent()
                        val workspace = WorkspaceFolderAccess(applicationContext).root
                        val args = manager.commandArguments("bash", listOf("-c", stopScript), workspace)
                        val stopBuilder = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot)
                        try {
                            val stopProcess = stopBuilder.start()
                            if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                                stopProcess.destroy()
                                if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                    stopProcess.destroyForcibly()
                                    stopProcess.waitFor(1, TimeUnit.SECONDS)
                                }
                            }
                        } finally {
                            manager.cleanupProotTempDirectory(stopBuilder)
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.let { process ->
                    if (process.isAlive) process.destroy()
                    if (process.isAlive && !process.waitFor(750, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(750, TimeUnit.MILLISECONDS)
                    }
                }
                desktopProcess = null
                cleanupDesktopProotTempDirectory()
                activeDisplayMode = null
                activeNativeCookieHex = null
                setSessionActive(false)

                if (switchToXsdl) {
                    statePreferences().edit().putBoolean(KEY_PENDING_XSDL_HANDOFF, true).commit()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (switchToXsdl) postXsdlHandoffNotification()

                // Store the hand-off before the broadcast and broadcast before stopSelf.
                // A recreated Activity can recover from the preference if it missed this event.
                sendBroadcast(
                    Intent(ACTION_STOPPED)
                        .setPackage(packageName)
                        .putExtra(EXTRA_XSDL_HANDOFF, switchToXsdl)
                )
                if (startId != null) stopSelf(startId) else stopSelf()
            }
        }
        shutdownJob = stopJob
        stopJob.invokeOnCompletion {
            if (shutdownJob === stopJob) shutdownJob = null
        }
    }

    private fun cleanupDesktopProotTempDirectory() {
        val builder = desktopProotProcessBuilder ?: return
        desktopProotProcessBuilder = null
        runCatching {
            UbuntuRuntimeManager(applicationContext).cleanupProotTempDirectory(builder)
        }.onFailure {
            AppFileLogger.warn("UbuntuDesktop", "Unable to clean desktop PRoot scratch directory: ${it.message}")
        }
    }

    private fun postXsdlHandoffNotification() {
        val openActivity = Intent(this, NativeX11DesktopActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        val pendingIntent = PendingIntent.getActivity(
            this,
            HANDOFF_NOTIFICATION_ID,
            openActivity,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Continue Ubuntu desktop switch")
            .setContentText("Tap to open XServer XSDL and continue the desktop session.")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(HANDOFF_NOTIFICATION_ID, notification)
    }

    private fun statePreferences() =
        getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)

    private fun setSessionActive(active: Boolean) {
        statePreferences().edit().putBoolean(KEY_SESSION_ACTIVE, active).apply()
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        stopDesktop(startId = startId)
    }

    override fun onDestroy() {
        if (!shutdownRequested) {
            shutdownJob?.cancel()
            desktopProcess?.let { process ->
                if (process.isAlive) process.destroy()
                if (process.isAlive && !runCatching {
                        process.waitFor(750, TimeUnit.MILLISECONDS)
                    }.getOrDefault(false)) {
                    process.destroyForcibly()
                }
            }
            desktopProcess = null
            cleanupDesktopProotTempDirectory()
            setSessionActive(false)
        }
        scope.cancel()
        // Do not cancel shutdownScope here. stopDesktop() owns its completion and
        // broadcasts ACTION_STOPPED before stopSelf() causes this callback.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_XSDL_HANDOFF = "switch_to_xsdl"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202
        private const val HANDOFF_NOTIFICATION_ID = NOTIFICATION_ID + 2
        private const val STATE_PREFERENCES = "ubuntu_desktop_service_state"
        private const val KEY_SESSION_ACTIVE = "session_active"
        private const val KEY_PENDING_XSDL_HANDOFF = "pending_xsdl_handoff"

        fun startNativeX11(context: Context, cookieHex: String) {
            require(cookieHex.matches(Regex("^[0-9a-fA-F]{32}$"))) {
                "Native X11 authorization cookie must be 128 bits."
            }
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
                    .putExtra(EXTRA_DISPLAY_MODE, MODE_NATIVE_X11)
                    .putExtra(EXTRA_X11_COOKIE_HEX, cookieHex)
            )
        }

        fun startXsdl(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
                    .putExtra(EXTRA_DISPLAY_MODE, MODE_XSDL)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }

        fun stopForXsdl(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java)
                    .setAction(ACTION_STOP)
                    .putExtra(EXTRA_XSDL_HANDOFF, true)
            )
        }

        fun isSessionActive(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_SESSION_ACTIVE, false)

        fun hasPendingXsdlHandoff(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_PENDING_XSDL_HANDOFF, false)

        fun clearPendingXsdlHandoff(context: Context) {
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PENDING_XSDL_HANDOFF, false).apply()
            context.applicationContext.getSystemService(NotificationManager::class.java)
                .cancel(HANDOFF_NOTIFICATION_ID)
        }
    }
}
}PIXBUF_SYSTEM_CACHE" /root/.cache/oreshnik/gdk-pixbuf-loaders.cache <<'PY'
        import pathlib
        import sys
        source, destination = map(pathlib.Path, sys.argv[1:])
        content = source.read_text()
        blocks = content.split("\n\n")
        kept = [block for block in blocks if "glycin" not in block.lower()]
        removed = len(blocks) - len(kept)
        if removed < 1:
            raise SystemExit("System GdkPixbuf cache has no Glycin block to exclude")
        result = "\n\n".join(kept).rstrip() + "\n"
        if "image/svg+xml" not in result or not any(
            "svg" in block.lower() and "image/svg+xml" in block.lower() for block in kept
        ):
            raise SystemExit("No legacy SVG loader remains after excluding Glycin")
        destination.write_text(result)
        destination.chmod(0o600)
        print(f"Excluded {removed} Glycin GdkPixbuf loader block(s); legacy SVG loader retained")
        PY
        export GDK_PIXBUF_MODULE_FILE=/root/.cache/oreshnik/gdk-pixbuf-loaders.cache
        if command -v gdk-pixbuf-thumbnailer >/dev/null 2>&1; then
          gdk-pixbuf-thumbnailer -s 64 /usr/share/icons/Adwaita/scalable/status/image-missing.svg /tmp/oreshnik-svg-loader-probe.png
          test -s /tmp/oreshnik-svg-loader-probe.png
          rm -f /tmp/oreshnik-svg-loader-probe.png
        fi
        # GTK's direct Glycin SVG loader bypasses GDK_PIXBUF_MODULE_FILE and
        # starts nested bubblewrap, which cannot create namespaces under PRoot.
        # Disable only the Glycin SVG loader config; librsvg remains available
        # through the filtered legacy GdkPixbuf cache above.
        GLYCIN_SVG_CONFIG_COUNT=0
        while IFS= read -r glycin_svg_config; do
          [ -n "${'$'}glycin_svg_config" ] || continue
          mv "${'$'}glycin_svg_config" "${'$'}glycin_svg_config.oreshnik-disabled"
          GLYCIN_SVG_CONFIG_COUNT=${'$'}((GLYCIN_SVG_CONFIG_COUNT + 1))
        done < <(find /usr/share/glycin-loaders -type f -path '*/conf.d/glycin-svg.conf' -print)
        if [ "${'$'}GLYCIN_SVG_CONFIG_COUNT" -lt 1 ]; then
          echo 'Unable to locate the Glycin SVG loader config; refusing to start unstable XFCE.' >&2
          exit 80
        fi
        if find /usr/share/glycin-loaders -type f -path '*/conf.d/glycin-svg.conf' -print -quit | grep -q .; then
          echo 'Glycin SVG loader config is still active after isolation.' >&2
          exit 81
        fi
        echo NATIVE_XFCE_GLYCIN_SVG_DISABLED
        echo NATIVE_XFCE_PIXBUF_LEGACY_LOADERS_READY
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
        DISPLAY_COOKIE_HEX='__COOKIE_HEX__' python3 - <<'PY'
        import hashlib
        import os
        import socket
        import struct

        cookie = bytes.fromhex(os.environ["DISPLAY_COOKIE_HEX"])
        if len(cookie) != 16:
            raise SystemExit("X11 authorization cookie must be exactly 16 bytes")

        records = (
            (0, socket.inet_aton("127.0.0.1"), b"100"),
            (65535, b"", b"100"),
        )
        with open("/root/.Xauthority", "wb") as authority:
            for family, address, number in records:
                fields = (address, number, b"MIT-MAGIC-COOKIE-1", cookie)
                authority.write(struct.pack(">H", family))
                for value in fields:
                    authority.write(struct.pack(">H", len(value)))
                    authority.write(value)
        os.chmod("/root/.Xauthority", 0o600)
        print("XAUTHORITY_COOKIE_SHA256=" + hashlib.sha256(cookie).hexdigest())
        print("XAUTHORITY_RECORDS=FamilyInternet,FamilyWild")
        PY
        export DISPLAY=127.0.0.1:100
        export XAUTHORITY=/root/.Xauthority
        xdpyinfo -display "${'$'}DISPLAY" >/tmp/oreshnik-x11-authenticated-startup.txt 2>&1 || {
          echo "Embedded X11 authorization failed before XFCE launch." >&2
          cat /tmp/oreshnik-x11-authenticated-startup.txt >&2
          exit 72
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- env DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
          xfce4-session > /root/.config/xfce4/native-xfce.log 2>&1 &
        XFCE_PID=${'$'}!
        XFCE_READY=0
        for attempt in ${'$'}(seq 1 120); do
          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before native X11 became ready.' >&2
            tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or authenticated native X11 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        native_wm_ready() {
          DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority \
            xprop -display 127.0.0.1:100 -root _NET_SUPPORTING_WM_CHECK \
            >/tmp/oreshnik-native-wm-check.txt 2>&1 &&
            grep -q 'window id #' /tmp/oreshnik-native-wm-check.txt
        }
        if ! native_wm_ready; then
          echo 'XFCE session is missing EWMH window-manager registration; replacing xfwm4.'
          DISPLAY=127.0.0.1:100 XAUTHORITY=/root/.Xauthority xfwm4 --replace --daemon >>/root/.config/xfce4/native-xfce.log 2>&1 || true
        fi
        WM_READY=0
        for attempt in ${'$'}(seq 1 40); do
          if native_wm_ready; then
            WM_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}WM_READY" -ne 1 ]; then
          echo 'xfwm4 did not register _NET_SUPPORTING_WM_CHECK for native display.' >&2
          cat /tmp/oreshnik-native-wm-check.txt >&2 || true
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          pgrep -a -x xfwm4 >&2 || true
          ps -ef >&2 || true
          exit 78
        fi
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo NATIVE_X11_XFCE_READY
        if wait "${'$'}XFCE_PID"; then
          XFCE_EXIT_CODE=0
        else
          XFCE_EXIT_CODE=${'$'}?
        fi
        echo "NATIVE_XFCE_SESSION_EXIT_CODE=${'$'}XFCE_EXIT_CODE" >&2
        echo "NATIVE_XFCE_SESSION_DIAGNOSTICS_BEGIN" >&2
        tail -n 180 /root/.config/xfce4/native-xfce.log >&2 || true
        ps -ef >&2 || true
        echo "NATIVE_XFCE_SESSION_DIAGNOSTICS_END" >&2
        exit "${'$'}XFCE_EXIT_CODE"
    """.trimIndent().replace("__COOKIE_HEX__", cookieHex)

    /** Start XFCE against the standalone XServer XSDL app's native X11 display. */
    private fun buildXsdlScript(): String = """
        set -eu
        # Avoid glycin's nested bwrap SVG loader (see buildNativeX11Script).
        export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
        export DISPLAY=127.0.0.1:0
        unset XAUTHORITY
        # XSDL's default startup splash runs xhost +. Wait for it, then lock X11 to loopback.
        XHOST_RESET_SEEN=0
        for attempt in ${'$'}(seq 1 60); do
          XHOST_OUTPUT="${'$'}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          if printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled' &&
             printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1'; then
            XHOST_RESET_SEEN=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XHOST_RESET_SEEN" -ne 1 ]; then
          echo 'XServer XSDL did not complete its initial X11 startup access-control step.' >&2
          exit 76
        fi
        xhost - +127.0.0.1
        XHOST_OUTPUT="${'$'}(xhost)"
        printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
        printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 77
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- env DISPLAY=127.0.0.1:0 \
          xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'$'}!
        XFCE_READY=0
        for attempt in ${'$'}(seq 1 120); do
          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        xsdl_wm_ready() {
          DISPLAY=127.0.0.1:0 \
            xprop -display 127.0.0.1:0 -root _NET_SUPPORTING_WM_CHECK \
            >/tmp/oreshnik-xsdl-wm-check.txt 2>&1 &&
            grep -q 'window id #' /tmp/oreshnik-xsdl-wm-check.txt
        }
        if ! xsdl_wm_ready; then
          echo 'XFCE session is missing EWMH window-manager registration; replacing xfwm4.'
          DISPLAY=127.0.0.1:0 xfwm4 --replace --daemon >>/root/.config/xfce4/xsdl-xfce.log 2>&1 || true
        fi
        WM_READY=0
        for attempt in ${'$'}(seq 1 40); do
          if xsdl_wm_ready; then
            WM_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'$'}WM_READY" -ne 1 ]; then
          echo 'xfwm4 did not register _NET_SUPPORTING_WM_CHECK for xsdl display.' >&2
          cat /tmp/oreshnik-xsdl-wm-check.txt >&2 || true
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          pgrep -a -x xfwm4 >&2 || true
          ps -ef >&2 || true
          exit 78
        fi
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        while kill -0 "${'$'}XFCE_PID" 2>/dev/null; do
          xhost - +127.0.0.1 || exit 77
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop(switchToXsdl: Boolean = false, startId: Int? = null) {
        shutdownRequested = true
        val stopJob = shutdownScope.launch {
            lifecycleMutex.withLock {
                // A newer start supersedes this stop if it arrived before cleanup began.
                if (startId != null && startId != latestStartId) return@withLock
                runCatching {
                    val manager = UbuntuRuntimeManager(applicationContext)
                    if (manager.isInstalled()) {
                        val stopScript = """
                            pkill -TERM -x xfce4-session 2>/dev/null || true
                            pkill -TERM -x xfce4-panel 2>/dev/null || true
                            pkill -TERM -x xfdesktop 2>/dev/null || true
                            pkill -TERM -x xfwm4 2>/dev/null || true
                            pkill -TERM -x xfsettingsd 2>/dev/null || true
                            pkill -TERM -x xfconfd 2>/dev/null || true
                            pkill -TERM -x xfce4-notifyd 2>/dev/null || true
                        """.trimIndent()
                        val workspace = WorkspaceFolderAccess(applicationContext).root
                        val args = manager.commandArguments("bash", listOf("-c", stopScript), workspace)
                        val stopBuilder = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot)
                        try {
                            val stopProcess = stopBuilder.start()
                            if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                                stopProcess.destroy()
                                if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                    stopProcess.destroyForcibly()
                                    stopProcess.waitFor(1, TimeUnit.SECONDS)
                                }
                            }
                        } finally {
                            manager.cleanupProotTempDirectory(stopBuilder)
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.let { process ->
                    if (process.isAlive) process.destroy()
                    if (process.isAlive && !process.waitFor(750, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(750, TimeUnit.MILLISECONDS)
                    }
                }
                desktopProcess = null
                cleanupDesktopProotTempDirectory()
                activeDisplayMode = null
                activeNativeCookieHex = null
                setSessionActive(false)

                if (switchToXsdl) {
                    statePreferences().edit().putBoolean(KEY_PENDING_XSDL_HANDOFF, true).commit()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (switchToXsdl) postXsdlHandoffNotification()

                // Store the hand-off before the broadcast and broadcast before stopSelf.
                // A recreated Activity can recover from the preference if it missed this event.
                sendBroadcast(
                    Intent(ACTION_STOPPED)
                        .setPackage(packageName)
                        .putExtra(EXTRA_XSDL_HANDOFF, switchToXsdl)
                )
                if (startId != null) stopSelf(startId) else stopSelf()
            }
        }
        shutdownJob = stopJob
        stopJob.invokeOnCompletion {
            if (shutdownJob === stopJob) shutdownJob = null
        }
    }

    private fun cleanupDesktopProotTempDirectory() {
        val builder = desktopProotProcessBuilder ?: return
        desktopProotProcessBuilder = null
        runCatching {
            UbuntuRuntimeManager(applicationContext).cleanupProotTempDirectory(builder)
        }.onFailure {
            AppFileLogger.warn("UbuntuDesktop", "Unable to clean desktop PRoot scratch directory: ${it.message}")
        }
    }

    private fun postXsdlHandoffNotification() {
        val openActivity = Intent(this, NativeX11DesktopActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        val pendingIntent = PendingIntent.getActivity(
            this,
            HANDOFF_NOTIFICATION_ID,
            openActivity,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Continue Ubuntu desktop switch")
            .setContentText("Tap to open XServer XSDL and continue the desktop session.")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(HANDOFF_NOTIFICATION_ID, notification)
    }

    private fun statePreferences() =
        getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)

    private fun setSessionActive(active: Boolean) {
        statePreferences().edit().putBoolean(KEY_SESSION_ACTIVE, active).apply()
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        stopDesktop(startId = startId)
    }

    override fun onDestroy() {
        if (!shutdownRequested) {
            shutdownJob?.cancel()
            desktopProcess?.let { process ->
                if (process.isAlive) process.destroy()
                if (process.isAlive && !runCatching {
                        process.waitFor(750, TimeUnit.MILLISECONDS)
                    }.getOrDefault(false)) {
                    process.destroyForcibly()
                }
            }
            desktopProcess = null
            cleanupDesktopProotTempDirectory()
            setSessionActive(false)
        }
        scope.cancel()
        // Do not cancel shutdownScope here. stopDesktop() owns its completion and
        // broadcasts ACTION_STOPPED before stopSelf() causes this callback.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_XSDL_HANDOFF = "switch_to_xsdl"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202
        private const val HANDOFF_NOTIFICATION_ID = NOTIFICATION_ID + 2
        private const val STATE_PREFERENCES = "ubuntu_desktop_service_state"
        private const val KEY_SESSION_ACTIVE = "session_active"
        private const val KEY_PENDING_XSDL_HANDOFF = "pending_xsdl_handoff"

        fun startNativeX11(context: Context, cookieHex: String) {
            require(cookieHex.matches(Regex("^[0-9a-fA-F]{32}$"))) {
                "Native X11 authorization cookie must be 128 bits."
            }
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
                    .putExtra(EXTRA_DISPLAY_MODE, MODE_NATIVE_X11)
                    .putExtra(EXTRA_X11_COOKIE_HEX, cookieHex)
            )
        }

        fun startXsdl(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
                    .putExtra(EXTRA_DISPLAY_MODE, MODE_XSDL)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }

        fun stopForXsdl(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java)
                    .setAction(ACTION_STOP)
                    .putExtra(EXTRA_XSDL_HANDOFF, true)
            )
        }

        fun isSessionActive(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_SESSION_ACTIVE, false)

        fun hasPendingXsdlHandoff(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_PENDING_XSDL_HANDOFF, false)

        fun clearPendingXsdlHandoff(context: Context) {
            context.applicationContext.getSharedPreferences(STATE_PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PENDING_XSDL_HANDOFF, false).apply()
            context.applicationContext.getSystemService(NotificationManager::class.java)
                .cancel(HANDOFF_NOTIFICATION_ID)
        }
    }
}
