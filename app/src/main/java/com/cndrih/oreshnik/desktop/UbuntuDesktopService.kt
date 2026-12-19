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
import kotlinx.coroutines.withContext

/** Owns the Ubuntu XFCE + TigerVNC + noVNC processes while the desktop is open. */
class UbuntuDesktopService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var desktopProcess: Process? = null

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(NOTIFICATION_ID, notification)

        if (desktopProcess?.isAlive != true) {
            scope.launch {
                runCatching {
                    val manager = UbuntuRuntimeManager(applicationContext)
                    check(manager.isInstalled()) {
                        "Ubuntu is not ready yet. Complete Ubuntu runtime setup in Oreshnik Settings first."
                    }
                    val xstartup = File(manager.rootfs, "root/.config/tigervnc/xstartup")
                    xstartup.parentFile?.mkdirs()
                    xstartup.writeText("#!/bin/sh\nexec dbus-run-session -- startxfce4\n")
                    xstartup.setExecutable(true, false)
                    val credentials = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val vncPassword = credentials.getString(KEY_VNC_PASSWORD, null)
                        ?: buildString(8) {
                            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
                            val random = SecureRandom()
                            repeat(8) { append(alphabet[random.nextInt(alphabet.length)]) }
                        }.also { credentials.edit().putString(KEY_VNC_PASSWORD, it).apply() }
                    val script = """
                        set -eu
                        # TigerVNC now uses XDG's ~/.config/tigervnc location. Preserve
                        # any legacy state without triggering the wrapper's failing auto-migration.
                        if [ -d /root/.vnc ]; then
                          legacy_dir="/root/.vnc.legacy.$(date +%s)"
                          mv /root/.vnc /root/.vnc.legacy.$(date +%s)
                          echo "Preserved legacy TigerVNC data in a timestamped .vnc.legacy directory."
                        fi
                        mkdir -p /root/.config/tigervnc
                        if command -v vncpasswd >/dev/null 2>&1; then VNC_PASSWD=vncpasswd
                        elif command -v tigervncpasswd >/dev/null 2>&1; then VNC_PASSWD=tigervncpasswd
                        else echo 'TigerVNC password utility is missing.' >&2; exit 127; fi
                        printf '%s\n' '$vncPassword' | "${'$'}VNC_PASSWD" -f > /root/.config/tigervnc/passwd
                        chmod 600 /root/.config/tigervnc/passwd
                        test "$(stat -c '%a' /root/.config/tigervnc/passwd)" = 600
                        if ! pgrep -a -x Xtigervnc 2>/dev/null | grep -qE ' :1($| )'; then
                          tigervncserver :1 -localhost yes -SecurityTypes VncAuth -PasswordFile /root/.config/tigervnc/passwd -geometry 1280x720 -depth 24
                        fi
                        XFCE_READY=0
                        for attempt in $(seq 1 40); do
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
                          echo 'XFCE session did not become ready on display :1.' >&2
                          for logfile in /root/.config/tigervnc/*.log; do
                            [ -f "${'$'}logfile" ] && tail -n 100 "${'$'}logfile" >&2 || true
                          done
                          ps -ef >&2 || true
                          exit 70
                        fi
                        echo 'XFCE session, panel, desktop, window manager and X11 display are ready.'
                        exec websockify --host=127.0.0.1 --web=/usr/share/novnc 6080 127.0.0.1:5901
                    """.trimIndent()
                    val args = manager.commandArguments("bash", listOf("-c", script), filesDir)
                    desktopProcess = ProcessBuilder(listOf(manager.prootExecutable().absolutePath) + args)
                        .redirectErrorStream(true)
                        .redirectOutput(File(manager.persistentLogDirectory, "desktop-session.log"))
                        .also(manager::configureProot)
                        .start()
                    var ready = false
                    for (attempt in 0 until 40) {
                        if (desktopProcess?.isAlive != true) error("Ubuntu desktop process exited. Check Settings > Ubuntu runtime logs.")
                        ready = runCatching {
                            Socket().use { socket -> socket.connect(InetSocketAddress("127.0.0.1", 6080), 350) }
                            true
                        }.getOrDefault(false)
                        if (ready) break
                        delay(500)
                    }
                    check(ready) { "Ubuntu desktop did not open its local VNC gateway on port 6080. Check Ubuntu runtime logs." }
                    sendBroadcast(Intent(ACTION_READY).setPackage(packageName))
                    AppFileLogger.info("UbuntuDesktop", "XFCE desktop and noVNC gateway are ready on localhost:6080.")
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to start Ubuntu desktop", error)
                    sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName).putExtra(EXTRA_ERROR, error.message))
                    stopDesktop()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopDesktop() {
        scope.launch {
            runCatching {
                val manager = UbuntuRuntimeManager(applicationContext)
                if (manager.isInstalled()) {
                    val args = manager.commandArguments("bash", listOf("-c", "tigervncserver -kill :1 >/dev/null 2>&1 || true"), filesDir)
                    ProcessBuilder(listOf(manager.prootExecutable().absolutePath) + args).also(manager::configureProot).start().waitFor()
                }
            }
            desktopProcess?.destroy()
            if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
            desktopProcess = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
        }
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
}legacy_dir"
                          echo "Preserved legacy TigerVNC data at ${'"
                        fi
                        mkdir -p /root/.config/tigervnc
                        if command -v vncpasswd >/dev/null 2>&1; then VNC_PASSWD=vncpasswd
                        elif command -v tigervncpasswd >/dev/null 2>&1; then VNC_PASSWD=tigervncpasswd
                        else echo 'TigerVNC password utility is missing.' >&2; exit 127; fi
                        printf '%s\n' '$vncPassword' | "${'$'}VNC_PASSWD" -f > /root/.config/tigervnc/passwd
                        chmod 600 /root/.config/tigervnc/passwd
                        test "$(stat -c '%a' /root/.config/tigervnc/passwd)" = 600
                        if ! pgrep -a -x Xtigervnc 2>/dev/null | grep -qE ' :1($| )'; then
                          tigervncserver :1 -localhost yes -SecurityTypes VncAuth -PasswordFile /root/.config/tigervnc/passwd -geometry 1280x720 -depth 24
                        fi
                        XFCE_READY=0
                        for attempt in $(seq 1 40); do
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
                          echo 'XFCE session did not become ready on display :1.' >&2
                          for logfile in /root/.config/tigervnc/*.log; do
                            [ -f "${'$'}logfile" ] && tail -n 100 "${'$'}logfile" >&2 || true
                          done
                          ps -ef >&2 || true
                          exit 70
                        fi
                        echo 'XFCE session, panel, desktop, window manager and X11 display are ready.'
                        exec websockify --host=127.0.0.1 --web=/usr/share/novnc 6080 127.0.0.1:5901
                    """.trimIndent()
                    val args = manager.commandArguments("bash", listOf("-c", script), filesDir)
                    desktopProcess = ProcessBuilder(listOf(manager.prootExecutable().absolutePath) + args)
                        .redirectErrorStream(true)
                        .redirectOutput(File(manager.persistentLogDirectory, "desktop-session.log"))
                        .also(manager::configureProot)
                        .start()
                    var ready = false
                    for (attempt in 0 until 40) {
                        if (desktopProcess?.isAlive != true) error("Ubuntu desktop process exited. Check Settings > Ubuntu runtime logs.")
                        ready = runCatching {
                            Socket().use { socket -> socket.connect(InetSocketAddress("127.0.0.1", 6080), 350) }
                            true
                        }.getOrDefault(false)
                        if (ready) break
                        delay(500)
                    }
                    check(ready) { "Ubuntu desktop did not open its local VNC gateway on port 6080. Check Ubuntu runtime logs." }
                    sendBroadcast(Intent(ACTION_READY).setPackage(packageName))
                    AppFileLogger.info("UbuntuDesktop", "XFCE desktop and noVNC gateway are ready on localhost:6080.")
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to start Ubuntu desktop", error)
                    sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName).putExtra(EXTRA_ERROR, error.message))
                    stopDesktop()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopDesktop() {
        scope.launch {
            runCatching {
                val manager = UbuntuRuntimeManager(applicationContext)
                if (manager.isInstalled()) {
                    val args = manager.commandArguments("bash", listOf("-c", "tigervncserver -kill :1 >/dev/null 2>&1 || true"), filesDir)
                    ProcessBuilder(listOf(manager.prootExecutable().absolutePath) + args).also(manager::configureProot).start().waitFor()
                }
            }
            desktopProcess?.destroy()
            if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
            desktopProcess = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
        }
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
}legacy_dir"
                        fi
                        mkdir -p /root/.config/tigervnc
                        if command -v vncpasswd >/dev/null 2>&1; then VNC_PASSWD=vncpasswd
                        elif command -v tigervncpasswd >/dev/null 2>&1; then VNC_PASSWD=tigervncpasswd
                        else echo 'TigerVNC password utility is missing.' >&2; exit 127; fi
                        printf '%s\n' '$vncPassword' | "${'$'}VNC_PASSWD" -f > /root/.config/tigervnc/passwd
                        chmod 600 /root/.config/tigervnc/passwd
                        test "$(stat -c '%a' /root/.config/tigervnc/passwd)" = 600
                        if ! pgrep -a -x Xtigervnc 2>/dev/null | grep -qE ' :1($| )'; then
                          tigervncserver :1 -localhost yes -SecurityTypes VncAuth -PasswordFile /root/.config/tigervnc/passwd -geometry 1280x720 -depth 24
                        fi
                        XFCE_READY=0
                        for attempt in $(seq 1 40); do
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
                          echo 'XFCE session did not become ready on display :1.' >&2
                          for logfile in /root/.config/tigervnc/*.log; do
                            [ -f "${'$'}logfile" ] && tail -n 100 "${'$'}logfile" >&2 || true
                          done
                          ps -ef >&2 || true
                          exit 70
                        fi
                        echo 'XFCE session, panel, desktop, window manager and X11 display are ready.'
                        exec websockify --host=127.0.0.1 --web=/usr/share/novnc 6080 127.0.0.1:5901
                    """.trimIndent()
                    val args = manager.commandArguments("bash", listOf("-c", script), filesDir)
                    desktopProcess = ProcessBuilder(listOf(manager.prootExecutable().absolutePath) + args)
                        .redirectErrorStream(true)
                        .redirectOutput(File(manager.persistentLogDirectory, "desktop-session.log"))
                        .also(manager::configureProot)
                        .start()
                    var ready = false
                    for (attempt in 0 until 40) {
                        if (desktopProcess?.isAlive != true) error("Ubuntu desktop process exited. Check Settings > Ubuntu runtime logs.")
                        ready = runCatching {
                            Socket().use { socket -> socket.connect(InetSocketAddress("127.0.0.1", 6080), 350) }
                            true
                        }.getOrDefault(false)
                        if (ready) break
                        delay(500)
                    }
                    check(ready) { "Ubuntu desktop did not open its local VNC gateway on port 6080. Check Ubuntu runtime logs." }
                    sendBroadcast(Intent(ACTION_READY).setPackage(packageName))
                    AppFileLogger.info("UbuntuDesktop", "XFCE desktop and noVNC gateway are ready on localhost:6080.")
                }.onFailure { error ->
                    AppFileLogger.error("UbuntuDesktop", "Unable to start Ubuntu desktop", error)
                    sendBroadcast(Intent(ACTION_FAILED).setPackage(packageName).putExtra(EXTRA_ERROR, error.message))
                    stopDesktop()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopDesktop() {
        scope.launch {
            runCatching {
                val manager = UbuntuRuntimeManager(applicationContext)
                if (manager.isInstalled()) {
                    val args = manager.commandArguments("bash", listOf("-c", "tigervncserver -kill :1 >/dev/null 2>&1 || true"), filesDir)
                    ProcessBuilder(listOf(manager.prootExecutable().absolutePath) + args).also(manager::configureProot).start().waitFor()
                }
            }
            desktopProcess?.destroy()
            if (desktopProcess?.isAlive == true) desktopProcess?.destroyForcibly()
            desktopProcess = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
        }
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
