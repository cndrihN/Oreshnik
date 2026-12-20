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
    private val lifecycleMutex = Mutex()
    private var desktopProcess: Process? = null
    private var activeDisplayMode: String? = null
    private var activeNativeCookieHex: String? = null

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
        if (intent?.action == ACTION_STOP) {
            stopDesktop()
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
            Intent(this, NativeX11DesktopActivity::class.java)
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
                    if (desktopProcess?.isAlive == true) {
                        if (activeDisplayMode == requestedDisplayMode && activeNativeCookieHex == nativeCookieHex) {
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
                        for (attempt in 0 until 120) {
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
                            "XServer XSDL did not open its local X11 display on 127.0.0.1:$XSDL_PORT. Keep XSDL open and try again."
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
                    desktopProcess = ProcessBuilder(listOf(manager.prootExecutable().absolutePath) + args)
                        .redirectErrorStream(true)
                        .redirectOutput(File(manager.persistentLogDirectory, "desktop-session.log"))
                        .also(manager::configureProot)
                        .start()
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
                                AppFileLogger.info(
                                    "UbuntuDesktop",
                                    "Ubuntu desktop process exited with code $exitCode."
                                )
                                desktopProcess = null
                                activeDisplayMode = null
                                activeNativeCookieHex = null
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                stopSelf()
                                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to start Ubuntu desktop", error)
                    sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName).putExtra(EXTRA_ERROR, error.message))
                    stopDesktop()
                    }
                }
            }
        return START_NOT_STICKY
    }

    private fun buildNativeX11Script(cookieHex: String): String = """
        set -eu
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
        import os
        import struct
        import socket
        cookie = bytes.fromhex(os.environ["DISPLAY_COOKIE_HEX"])
        if len(cookie) != 16:
            raise SystemExit("X11 cookie must be exactly 16 bytes")
        values = (socket.inet_aton("127.0.0.1"), b"100", b"MIT-MAGIC-COOKIE-1", cookie)
        with open("/root/.Xauthority", "wb") as authority:
            authority.write(struct.pack(">H", 0))
            for value in values:
                authority.write(struct.pack(">H", len(value)))
                authority.write(value)
        os.chmod("/root/.Xauthority", 0o600)
        PY
        export DISPLAY=127.0.0.1:100
        export XAUTHORITY=/root/.Xauthority
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/native-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
        {
          printf 'display=%s\n' "${'$'}DISPLAY"
          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo NATIVE_X11_XFCE_READY
        wait "${'$'}XFCE_PID"
    """.trimIndent().replace("__COOKIE_HEX__", cookieHex)

    /** Start XFCE against the standalone XServer XSDL app's native X11 display. */
    private fun buildXsdlScript(): String = """
        set -eu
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
        # XSDL's default startup splash runs "xhost +" once. Wait for that
        # startup helper to finish, then immediately restore access control.
        XHOST_RESET_SEEN=0
        for attempt in ${'$'}(seq 1 60); do
          XHOST_OUTPUT="${'$'}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'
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
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(seq 1 60); do
          XHOST_OUTPUT="${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          sleep 0.5
        done
        if [ "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}XHOST_RESET_SEEN" -ne 1 ]; then
          echo 'XServer XSDL did not complete its initial X11 startup access-control step.' >&2
          exit 76
        fi
        xhost - +127.0.0.1
        XHOST_OUTPUT="${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(xhost)"
        printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
        printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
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
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          if printf '%s\n' "${'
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
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(seq 1 60); do
          XHOST_OUTPUT="${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          sleep 0.5
        done
        if [ "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}XHOST_RESET_SEEN" -ne 1 ]; then
          echo 'XServer XSDL did not complete its initial X11 startup access-control step.' >&2
          exit 76
        fi
        xhost - +127.0.0.1
        XHOST_OUTPUT="${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(xhost)"
        printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
        printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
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
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control enabled' &&
             printf '%s\n' "${'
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
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(seq 1 60); do
          XHOST_OUTPUT="${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          sleep 0.5
        done
        if [ "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}XHOST_RESET_SEEN" -ne 1 ]; then
          echo 'XServer XSDL did not complete its initial X11 startup access-control step.' >&2
          exit 76
        fi
        xhost - +127.0.0.1
        XHOST_OUTPUT="${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(xhost)"
        printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
        printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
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
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1'; then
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
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(seq 1 60); do
          XHOST_OUTPUT="${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(xhost 2>/dev/null || true)"
          if printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control disabled'; then
            XHOST_RESET_SEEN=1
            break
          fi
          sleep 0.5
        done
        if [ "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}XHOST_RESET_SEEN" -ne 1 ]; then
          echo 'XServer XSDL did not complete its initial X11 startup access-control step.' >&2
          exit 76
        fi
        xhost - +127.0.0.1
        XHOST_OUTPUT="${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}(xhost)"
        printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
        printf '%s\n' "${'
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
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
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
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
             pgrep -x xfwm4 >/dev/null 2>&1 &&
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
          if ! xdpyinfo -display "${'$'}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'$'}XFCE_PID"
    """.trimIndent()
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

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
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1' || {
          echo 'XServer XSDL did not retain the localhost-only X11 access rule.' >&2
          exit 76
        }
        cat > /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'EOF'
        <?xml version="1.0" encoding="UTF-8"?>
        <channel name="xfwm4" version="1.0">
          <property name="general" type="empty">
            <property name="use_compositing" type="bool" value="false"/>
          </property>
        </channel>
        EOF
        dbus-run-session -- xfce4-session > /root/.config/xfce4/xsdl-xfce.log 2>&1 &
        XFCE_PID=${'!}!
        XFCE_READY=0
        for attempt in ${'(seq 1 120); do}(seq 1 120); do
          if ! kill -0 "${'XFCE_PID" 2>/dev/null; then}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before XServer XSDL became ready.' >&2
            tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'XFCE_READY" -ne 1 ]; then}XFCE_READY" -ne 1 ]; then
          echo 'XFCE or XServer XSDL display 127.0.0.1:0 did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/xsdl-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi
        {
          printf 'display=%s\n' "${'DISPLAY"}DISPLAY"
          printf 'xfce4-session=%s\n' "${'(pgrep -xo xfce4-session)"}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'(pgrep -xo xfce4-panel)"}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'(pgrep -xo xfdesktop)"}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'(pgrep -xo xfwm4)"}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo XSDL_XFCE_READY
        # Keep the service alive only while the external XSDL display is accepting clients.
        while kill -0 "${'XFCE_PID" 2>/dev/null; do}XFCE_PID" 2>/dev/null; do
          if ! xdpyinfo -display "${'DISPLAY" >/dev/null 2>&1; then}DISPLAY" >/dev/null 2>&1; then
            echo 'XServer XSDL display disconnected.' >&2
            exit 75
          fi
          sleep 2
        done
        wait "${'XFCE_PID"}XFCE_PID"
    """.trimIndent().replace("${'", "\\$")}", "\\$")
    private fun stopDesktop() {
        scope.launch {
            lifecycleMutex.withLock {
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
                        val stopProcess = ProcessBuilder(
                            listOf(manager.prootExecutable().absolutePath) + args
                        ).also(manager::configureProot).start()
                        if (!stopProcess.waitFor(5, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                            if (!stopProcess.waitFor(1, TimeUnit.SECONDS)) {
                                stopProcess.destroyForcibly()
                                stopProcess.waitFor(1, TimeUnit.SECONDS)
                            }
                        }
                    }
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to run the desktop stop command", error)
                }
                desktopProcess?.destroy()
                if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
                desktopProcess = null
                activeDisplayMode = null
                activeNativeCookieHex = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
            }
        }
    }

    /** Failsafe for Android versions that still enforce a dataSync time budget. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error("UbuntuDesktop", "Foreground-service time budget expired; stopping the desktop.")
        desktopProcess?.let { process ->
            if (process.isAlive) process.destroyForcibly()
        }
        desktopProcess = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
    }

    override fun onDestroy() {
        desktopProcess?.destroy()
        if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_READY = "com.cndrih.oreshnik.UBUNTU_DESKTOP_READY"
        const val ACTION_FAILED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_FAILED"
        const val ACTION_STOPPED = "com.cndrih.oreshnik.UBUNTU_DESKTOP_STOPPED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_UBUNTU_DESKTOP"
        private const val EXTRA_X11_COOKIE_HEX = "native_x11_cookie_hex"
        private const val EXTRA_DISPLAY_MODE = "display_mode"
        private const val MODE_NATIVE_X11 = "native-x11"
        private const val MODE_XSDL = "xsdl"
        const val XSDL_PACKAGE = "x.org.server"
        const val XSDL_PORT = 6000
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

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
    }
}
