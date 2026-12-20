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
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** Owns the Ubuntu XFCE + TigerVNC + noVNC processes while the desktop is open. */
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
        val nativeCookieHex = intent?.getStringExtra(EXTRA_X11_COOKIE_HEX)
        if (nativeCookieHex != null && !nativeCookieHex.matches(Regex("^[0-9a-fA-F]{32}$"))) {
            sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName)
                .putExtra(EXTRA_ERROR, "Native X11 cookie must contain exactly 32 hexadecimal characters."))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val requestedDisplayMode = if (nativeCookieHex == null) "vnc" else "native-x11"
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Ubuntu desktop is running")
            .setContentText("Tap to return to the Ubuntu desktop.")
            .setContentIntent(PendingIntent.getActivity(
                this, NOTIFICATION_ID, Intent(this, UbuntuDesktopActivity::class.java),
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
                        check(activeDisplayMode == requestedDisplayMode && activeNativeCookieHex == nativeCookieHex) {
                            "A different Ubuntu desktop display session is already running. Close it before switching display modes."
                        }
                        return@withLock
                    }
                    runCatching {
                    val manager = UbuntuRuntimeManager(applicationContext)
                    check(manager.isInstalled()) {
                        "Ubuntu is not ready yet. Complete Ubuntu runtime setup in Oreshnik Settings first."
                    }

                    val credentials = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val vncPassword = credentials.getString(KEY_VNC_PASSWORD, null)
                        ?: buildString(8) {
                            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
                            val random = SecureRandom()
                            repeat(8) { append(alphabet[random.nextInt(alphabet.length)]) }
                        }.also { credentials.edit().putString(KEY_VNC_PASSWORD, it).apply() }
                    val legacyScript = """
                        set -eu
                        # Clear stale GUI daemons from an interrupted session before reusing :1.
                        for stale in websockify Xtigervnc xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
                          pkill -TERM -x "${'$'}stale" 2>/dev/null || true
                        done
                        sleep 1
                        for stale in websockify Xtigervnc xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
                          pkill -KILL -x "${'$'}stale" 2>/dev/null || true
                        done
                        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
                        rm -f /tmp/.X1-lock /tmp/.X11-unix/X1

                        # Launch Xtigervnc directly. Ubuntu's tigervncserver wrapper attempts an
                        # automatic ~/.vnc -> ~/.config/tigervnc migration and fails on a
                        # persistent rootfs that already has both directories.
                        VNC_DIR=/root/.config/tigervnc
                        mkdir -p "${'$'}VNC_DIR"
                        if command -v vncpasswd >/dev/null 2>&1; then VNC_PASSWD=vncpasswd
                        elif command -v tigervncpasswd >/dev/null 2>&1; then VNC_PASSWD=tigervncpasswd
                        else echo 'TigerVNC password utility is missing.' >&2; exit 127; fi
                        printf '%s\n' '$vncPassword' | "${'$'}VNC_PASSWD" -f > "${'$'}VNC_DIR/passwd"
                        chmod 600 "${'$'}VNC_DIR/passwd"
                        test "${'$'}(stat -c '%a' "${'$'}VNC_DIR/passwd")" = 600

                        Xtigervnc :1 -desktop "Oreshnik Ubuntu Desktop" \
                          -geometry 1280x720 -depth 24 -rfbport 5901 -localhost yes \
                          -UseBlacklist=0 \
                          -SecurityTypes VncAuth -PasswordFile "${'$'}VNC_DIR/passwd" \
                          -ac > "${'$'}VNC_DIR/Xtigervnc.log" 2>&1 &
                        XVNC_PID=${'$'}!
                        XVNC_READY=0
                        for attempt in ${'$'}(seq 1 60); do
                          if ! kill -0 "${'$'}XVNC_PID" 2>/dev/null; then
                            echo 'Xtigervnc exited before opening display :1.' >&2
                            tail -n 100 "${'$'}VNC_DIR/Xtigervnc.log" >&2 || true
                            exit 71
                          fi
                          if test -S /tmp/.X11-unix/X1; then
                            XVNC_READY=1
                            break
                          fi
                          sleep 0.5
                        done
                        if [ "${'$'}XVNC_READY" -ne 1 ]; then
                          echo 'Xtigervnc did not create display :1.' >&2
                          tail -n 100 "${'$'}VNC_DIR/Xtigervnc.log" >&2 || true
                          exit 72
                        fi

                        export DISPLAY=:1
                        unset XAUTHORITY
                        dbus-run-session -- xfce4-session > "${'$'}VNC_DIR/xfce.log" 2>&1 &
                        XFCE_PID=${'$'}!
                        XFCE_READY=0
                        for attempt in ${'$'}(seq 1 60); do
                          if ! kill -0 "${'$'}XFCE_PID" 2>/dev/null; then
                            echo 'XFCE session manager exited early.' >&2
                            tail -n 100 "${'$'}VNC_DIR/xfce.log" >&2 || true
                            exit 73
                          fi
                          if pgrep -x xfce4-session >/dev/null 2>&1 &&
                             pgrep -x xfce4-panel >/dev/null 2>&1 &&
                             pgrep -x xfdesktop >/dev/null 2>&1 &&
                             pgrep -x xfwm4 >/dev/null 2>&1 &&
                             test -S /tmp/.X11-unix/X1; then
                            XFCE_READY=1
                            break
                          fi
                          sleep 0.5
                        done
                        if [ "${'$'}XFCE_READY" -ne 1 ]; then
                          echo 'XFCE session manager, panel, desktop and window manager did not become ready on display :1.' >&2
                          tail -n 100 "${'$'}VNC_DIR/xfce.log" >&2 || true
                          ps -ef >&2 || true
                          exit 74
                        fi
                        # Persist proof from this PRoot process view. Later workspace commands run
                        # in independent PRoot instances and cannot reliably enumerate these PIDs.
                        {
                          printf 'display=:1\n'
                          printf 'Xtigervnc=%s\n' "${'$'}XVNC_PID"
                          printf 'xfce4-session=%s\n' "${'$'}(pgrep -xo xfce4-session)"
                          printf 'xfce4-panel=%s\n' "${'$'}(pgrep -xo xfce4-panel)"
                          printf 'xfdesktop=%s\n' "${'$'}(pgrep -xo xfdesktop)"
                          printf 'xfwm4=%s\n' "${'$'}(pgrep -xo xfwm4)"
                        } > /tmp/oreshnik-xfce-session-ready.tmp
                        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
                        echo 'TigerVNC framebuffer and XFCE session, panel, desktop and window manager are ready.'
                        exec websockify --web=/usr/share/novnc 127.0.0.1:6080 127.0.0.1:5901
                    """.trimIndent()
                    val script = if (nativeCookieHex == null) legacyScript else buildNativeX11Script(nativeCookieHex)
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
                        ready = if (nativeCookieHex == null) {
                            runCatching {
                                Socket().use { socket -> socket.connect(InetSocketAddress("127.0.0.1", 6080), 350) }
                                true
                            }.getOrDefault(false)
                        } else {
                            desktopLog.isFile && runCatching {
                                desktopLog.readText().contains("NATIVE_X11_XFCE_READY")
                            }.getOrDefault(false)
                        }
                        if (ready) break
                        delay(500)
                    }
                    check(ready) {
                        if (nativeCookieHex == null) "Ubuntu desktop did not open its local VNC gateway on port 6080."
                        else "Native X11 display did not finish starting XFCE on 127.0.0.1:100."
                    }
                    sendBroadcast(Intent(ACTION_READY).setPackage(packageName))
                    AppFileLogger.info(
                        "UbuntuDesktop",
                        if (nativeCookieHex == null) "XFCE desktop and noVNC gateway are ready on localhost:6080."
                        else "XFCE desktop is ready on the native Android X11 display."
                    )
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to start Ubuntu desktop", error)
                    sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName).putExtra(EXTRA_ERROR, error.message))
                    stopDesktop()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNativeX11Script(cookieHex: String): String = """
        set -eu
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -TERM -x "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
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
                    .putExtra(EXTRA_X11_COOKIE_HEX, cookieHex)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}stale" 2>/dev/null || true
        done
        sleep 1
        for stale in xfce4-session xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd xfce4-notifyd; do
          pkill -KILL -x "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}stale" 2>/dev/null || true
        done
        rm -f /tmp/oreshnik-xfce-session-ready /tmp/oreshnik-xfce-session-ready.tmp
        mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml

        # The embedded X server requires MIT-MAGIC-COOKIE-1. Generate a standard
        # Xauthority record instead of disabling X11 access control.
        DISPLAY_COOKIE_HEX='$cookieHex' python3 - <<'PY'
        import os
        import struct

        cookie = bytes.fromhex(os.environ["DISPLAY_COOKIE_HEX"])
        if len(cookie) != 16:
            raise SystemExit("X11 cookie must be exactly 16 bytes")
        fields = (
            (0, struct.pack(">H", 0)),  # FamilyInternet
            (1, b"127.0.0.1"),
            (2, b"100"),
            (3, b"MIT-MAGIC-COOKIE-1"),
            (4, cookie),
        )
        with open("/root/.Xauthority", "wb") as authority:
            for _, value in fields:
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
        XFCE_PID=${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}!
        XFCE_READY=0
        for attempt in ${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}(seq 1 120); do
          if ! kill -0 "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}XFCE_PID" 2>/dev/null; then
            echo 'XFCE session manager exited before the native X11 desktop became ready.' >&2
            tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
            exit 73
          fi
          if pgrep -x xfce4-session >/dev/null 2>&1 &&
             pgrep -x xfce4-panel >/dev/null 2>&1 &&
             pgrep -x xfdesktop >/dev/null 2>&1 &&
             pgrep -x xfwm4 >/dev/null 2>&1 &&
             xdpyinfo -display "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}DISPLAY" >/dev/null 2>&1; then
            XFCE_READY=1
            break
          fi
          sleep 0.5
        done
        if [ "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}XFCE_READY" -ne 1 ]; then
          echo 'XFCE session, panel, desktop, window manager or native X11 authentication did not become ready.' >&2
          tail -n 120 /root/.config/xfce4/native-xfce.log >&2 || true
          ps -ef >&2 || true
          exit 74
        fi

        {
          printf 'display=%s\n' "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}DISPLAY"
          printf 'xfce4-session=%s\n' "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}(pgrep -xo xfce4-session)"
          printf 'xfce4-panel=%s\n' "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}(pgrep -xo xfce4-panel)"
          printf 'xfdesktop=%s\n' "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}(pgrep -xo xfdesktop)"
          printf 'xfwm4=%s\n' "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}(pgrep -xo xfwm4)"
        } > /tmp/oreshnik-xfce-session-ready.tmp
        mv /tmp/oreshnik-xfce-session-ready.tmp /tmp/oreshnik-xfce-session-ready
        echo NATIVE_X11_XFCE_READY
        wait "${'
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
}XFCE_PID"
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
                            pkill -TERM -x websockify 2>/dev/null || true
                            pkill -TERM -x Xtigervnc 2>/dev/null || true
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
        private const val CHANNEL_ID = "oreshnik_ubuntu_desktop"
        private const val PREFS = "ubuntu_desktop_credentials"
        private const val KEY_VNC_PASSWORD = "vnc_password"
        private const val NOTIFICATION_ID = 740202

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, UbuntuDesktopService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context, UbuntuDesktopService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
