package com.cndrih.oreshnik.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R
import hev.htproxy.TProxyService
import java.io.File
import java.net.InetAddress
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Device-wide SOCKS5 VPN adapter. The app's own package is excluded from the TUN interface
 * so its upstream SOCKS connection cannot loop back through the tunnel it is carrying.
 */
class OreshnikVpnService : VpnService() {
    private val state by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunnelMutex = Mutex()
    @Volatile private var activeConfigFile: File? = null
    @Volatile private var frameworkTunPfd: ParcelFileDescriptor? = null
    private var detachedTunFd = -1

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Remove orphaned plaintext configs from prior process lifetimes only when Hev is stopped.
        cleanupConfigIfStopped()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    tunnelMutex.withLock {
                        val stopped = stopTunnelInternal()
                        withContext(Dispatchers.Main) {
                            if (stopped) {
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                stopSelf(startId)
                            } else {
                                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
                            }
                        }
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                // Promote immediately on the main thread; DNS and native setup run on IO.
                startForegroundCompat(connecting = true)
                val url = intent.getStringExtra(EXTRA_URL).orEmpty()
                val username = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
                val password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
                serviceScope.launch {
                    tunnelMutex.withLock {
                        try {
                            startTunnel(url, username, password)
                        } catch (error: Exception) {
                            runCatching { TProxyService.TProxyStopService() }
                            closeDetachedTunFd()
                            closeFrameworkTunPfd()
                            val stillRunning = runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(true)
                            cleanupConfigIfStopped()
                            state.edit().putBoolean(KEY_ACTIVE, stillRunning).apply()
                            AppFileLogger.error("VpnService", "Unable to start SOCKS5 tunnel", error)
                            withContext(Dispatchers.Main) {
                                if (stillRunning) {
                                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
                                } else {
                                    stopForeground(STOP_FOREGROUND_REMOVE)
                                    stopSelf(startId)
                                }
                            }
                        }
                    }
                }
                return START_NOT_STICKY
            }
            else -> {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
    }

    private fun startForegroundCompat(connecting: Boolean = false) {
        val notification = buildNotification(connecting)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private suspend fun startTunnel(rawUrl: String, username: String, password: String) {
        require(username.isBlank() == password.isBlank()) {
            "SOCKS5 authentication requires both a username and password."
        }
        require(!username.any { it == '\n' || it == '\r' || it.code == 0 } &&
            !password.any { it == '\n' || it == '\r' || it.code == 0 }) {
            "SOCKS5 credentials cannot contain line breaks or null characters."
        }
        if (username.isNotBlank()) {
            require(username.toByteArray(Charsets.UTF_8).size in 1..255 &&
                password.toByteArray(Charsets.UTF_8).size in 1..255) {
                "SOCKS5 username and password must each be 1–255 UTF-8 bytes."
            }
        }
        if (TProxyService.TProxyIsRunning()) {
            val activeUrl = state.getString(KEY_URL, "").orEmpty()
            if (activeUrl == rawUrl) {
                state.edit().putBoolean(KEY_ACTIVE, true).apply()
                withContext(Dispatchers.Main) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
                }
                return
            }
            // Replace the running tunnel when the user selects a different proxy.
            val stopped = TProxyService.TProxyStopService()
            if (!stopped && TProxyService.TProxyIsRunning()) {
                throw IllegalStateException("The existing SOCKS5 tunnel could not be stopped; the new proxy was not applied.")
            }
            closeFrameworkTunPfd()
            cleanupConfigIfStopped()
            state.edit().putBoolean(KEY_ACTIVE, false).remove(KEY_URL).apply()
        } else {
            cleanupConfigIfStopped()
        }
        val uri = URI(rawUrl)
        require(uri.scheme.equals("socks5", ignoreCase = true)) {
            "Full-device VPN requires a SOCKS5 endpoint. HTTP proxies can only route supported Oreshnik API traffic."
        }
        val host = uri.host?.takeIf { it.isNotBlank() } ?: error("SOCKS5 host is missing")
        val port = uri.port.takeIf { it in 1..65535 } ?: error("SOCKS5 port is invalid")
        val upstreamIp = InetAddress.getAllByName(host).firstOrNull()?.hostAddress
            ?.substringBefore('%') ?: error("Could not resolve SOCKS5 host $host")

        val builder = Builder()
            .setSession("Oreshnik VPN")
            .setMtu(TUN_MTU)
            .addAddress(TUN_IPV4, 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(DNS_IPV4)
            .addAddress(TUN_IPV6, 126)
            .addRoute("::", 0)
            .addDnsServer(DNS_IPV6)

        // The tunnel's own process must reach the upstream SOCKS server over the physical network.
        builder.addDisallowedApplication(packageName)

        val pfd = builder.establish() ?: error("Android did not create the VPN interface. Grant the system VPN request and retry.")
        // Retain the framework descriptor: closing it is what tears down Android's tun0
        // network. Hev receives a duplicate only. If the native side were the sole owner,
        // a stopped hev loop could leave a zombie VPN default route that blackholes every
        // other socket on the device (including the CI adb transport).
        frameworkTunPfd = pfd
        detachedTunFd = pfd.dup().detachFd()
        withContext(Dispatchers.Main) { startForegroundCompat() }
        val configDir = File(cacheDir, "vpn").apply {
            require(mkdirs() || isDirectory) { "Unable to create private VPN configuration storage." }
        }
        // SOCKS credentials are placed only in the app-private cache; the file is retained
        // for the native tunnel's lifetime and removed after it stops.
        val config = File.createTempFile("hev-socks5-", ".yml", configDir)
        activeConfigFile = config
        config.setReadable(false, false)
        config.setWritable(false, false)
        config.setReadable(true, true)
        config.setWritable(true, true)
        try {
            config.writeText(buildString {
                appendLine("tunnel:")
                appendLine("  name: tun0")
                appendLine("  mtu: $TUN_MTU")
                appendLine("  ipv4: $TUN_IPV4")
                appendLine("  ipv6: '$TUN_IPV6'")
                appendLine("socks5:")
                appendLine("  address: '$upstreamIp'")
                appendLine("  port: $port")
                appendLine("  udp: 'udp'")
                if (username.isNotBlank()) appendLine("  username: '${yamlQuote(username)}'")
                if (password.isNotBlank()) appendLine("  password: '${yamlQuote(password)}'")
                appendLine("misc:")
                appendLine("  log-level: warn")
            })
        } catch (error: Exception) {
            config.delete()
            activeConfigFile = null
            throw error
        }

        val fd = detachedTunFd
        val started = TProxyService.TProxyStartService(config.absolutePath, fd)
        if (!started) {
            closeDetachedTunFd()
            closeFrameworkTunPfd()
            cleanupConfigIfStopped()
            error("Hev SOCKS5 tunnel refused to start. Check the upstream host, port and credentials.")
        }
        // Hev owns the duplicated descriptor after a successful start. The framework
        // descriptor stays with the service so stop always tears down tun0.
        detachedTunFd = -1
        state.edit().putBoolean(KEY_ACTIVE, true).putString(KEY_URL, rawUrl).apply()
        AppFileLogger.info("VpnService", "Device-wide SOCKS5 VPN started for $host:$port")
        withContext(Dispatchers.Main) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun closeDetachedTunFd() {
        if (detachedTunFd >= 0) {
            runCatching { ParcelFileDescriptor.adoptFd(detachedTunFd).close() }
            detachedTunFd = -1
        }
    }

    private fun closeFrameworkTunPfd() {
        frameworkTunPfd?.let { pfd -> runCatching { pfd.close() } }
        frameworkTunPfd = null
    }

    private fun cleanupConfigIfStopped() {
        if (runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(true)) return
        activeConfigFile?.let { runCatching { it.delete() } }
        activeConfigFile = null
        // Also clear orphaned cache configs if Android recreated the service process while stopped.
        runCatching {
            File(cacheDir, "vpn").listFiles()?.forEach { it.delete() }
        }
        runCatching { File(filesDir, "vpn/hev-socks5.yml").delete() }
    }

    private fun stopTunnelInternal(): Boolean {
        runCatching { TProxyService.TProxyStopService() }
            .onFailure { AppFileLogger.error("VpnService", "Native tunnel stop failed.", it) }
        closeDetachedTunFd()
        // Always close the framework descriptor, even if the native loop lags behind:
        // this is what removes Android's tun0 default route. Leaving it open keeps a
        // zombie VPN that routes device traffic (and adb) into a dead tunnel.
        closeFrameworkTunPfd()
        val stillRunning = runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(true)
        if (stillRunning) {
            // Preserve the config while the native process may still be reading it, and keep
            // the UI state honest rather than announcing a disconnect that did not happen.
            state.edit().putBoolean(KEY_ACTIVE, true).apply()
            AppFileLogger.error("VpnService", "Native tunnel remains active after the stop request; configuration was preserved.")
            return false
        }
        cleanupConfigIfStopped()
        state.edit().putBoolean(KEY_ACTIVE, false).remove(KEY_URL).apply()
        AppFileLogger.info("VpnService", "Device-wide SOCKS5 VPN stopped")
        return true
    }

    private fun stopTunnel() {
        serviceScope.launch {
            tunnelMutex.withLock {
                val stopped = stopTunnelInternal()
                withContext(Dispatchers.Main) {
                    if (stopped) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
                    }
                }
            }
        }
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        runCatching { TProxyService.TProxyStopService() }
            .onFailure { AppFileLogger.error("VpnService", "Native tunnel cleanup failed during service destruction.", it) }
        closeDetachedTunFd()
        closeFrameworkTunPfd()
        val stillRunning = runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(true)
        cleanupConfigIfStopped()
        state.edit().putBoolean(KEY_ACTIVE, stillRunning).apply()
        if (!stillRunning) state.edit().remove(KEY_URL).apply()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "Oreshnik VPN", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(connecting: Boolean = false): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, OreshnikVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle(if (connecting) "Oreshnik VPN connecting" else "Oreshnik VPN connected")
            .setContentText(
                if (connecting) "Preparing the selected SOCKS5 tunnel…"
                else "Device traffic is routed through the selected SOCKS5 proxy."
            )
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_close, "Disconnect", stopIntent)
            .build()
    }

    private fun yamlQuote(value: String): String = value.replace("'", "''")

    companion object {
        const val ACTION_START = "com.cndrih.oreshnik.vpn.START"
        const val ACTION_STOP = "com.cndrih.oreshnik.vpn.STOP"
        const val EXTRA_URL = "proxy_url"
        const val EXTRA_USERNAME = "proxy_username"
        const val EXTRA_PASSWORD = "proxy_password"
        private const val PREFS = "oreshnik_vpn"
        private const val KEY_ACTIVE = "active"
        private const val KEY_URL = "proxy_url"
        private const val CHANNEL_ID = "oreshnik_vpn"
        private const val NOTIFICATION_ID = 53021
        private const val TUN_MTU = 1500
        private const val TUN_IPV4 = "198.18.0.1"
        private const val TUN_IPV6 = "fc00::1"
        private const val DNS_IPV4 = "1.1.1.1"
        private const val DNS_IPV6 = "2606:4700:4700::1111"

        fun start(context: Context, url: String, username: String = "", password: String = "") {
            val intent = Intent(context, OreshnikVpnService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_USERNAME, username)
                .putExtra(EXTRA_PASSWORD, password)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, OreshnikVpnService::class.java).setAction(ACTION_STOP))
        }

        fun isActive(context: Context): Boolean {
            val state = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!state.getBoolean(KEY_ACTIVE, false)) return false
            val running = runCatching { TProxyService.TProxyIsRunning() }
                .onFailure { AppFileLogger.warn("VpnService", "Native tunnel status check failed (${it.javaClass.simpleName}).") }
                .getOrDefault(false)
            if (!running) state.edit().putBoolean(KEY_ACTIVE, false).apply()
            return running
        }
    }
}
