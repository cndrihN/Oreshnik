package com.cndrih.oreshnik.network

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.device.RootAccessManager

/**
 * Opt-in, root-backed packet-header diagnostics.
 *
 * Only iptables LOG metadata and rule counters are collected. No packet payload, TLS body,
 * HTTP authorization header, cookies, passwords or message contents are captured.
 * No packet capture files are written to storage.
 */
class TrafficCaptureManager(
    context: Context,
    private val root: RootAccessManager
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val notifications by lazy { app.getSystemService(NotificationManager::class.java) }

    fun isEnabled(): Boolean {
        if (!prefs.getBoolean(KEY_ENABLED, false)) return false
        val savedBoot = prefs.getInt(KEY_BOOT_COUNT, -1)
        val currentBoot = runCatching {
            Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        // iptables LOG rules do not survive an Android reboot. Clear the stale persisted state
        // rather than showing a false "Capturing" chip or blocking the Device Root switch.
        if (savedBoot >= 0 && currentBoot >= 0 && savedBoot != currentBoot) {
            prefs.edit().putBoolean(KEY_ENABLED, false)
                .remove(KEY_STARTED_AT).remove(KEY_BOOT_COUNT).apply()
            notifications.cancel(NOTIFICATION_ID)
            AppFileLogger.info("TrafficCapture", "Cleared stale capture state after Android reboot; the user must enable capture again.")
            return false
        }
        return true
    }

    suspend fun enable(): String {
        require(root.enabled) { "Enable Device Root (SU) in Settings before starting iptables traffic capture." }
        val output = try {
            root.executeCancellable(START_SCRIPT, 45000)
        } catch (error: Exception) {
            runCatching { root.executeCancellable(STOP_SCRIPT, 20000) }
            throw error
        }
        val bootCount = runCatching {
            Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        prefs.edit().putBoolean(KEY_ENABLED, true)
            .putLong(KEY_STARTED_AT, System.currentTimeMillis())
            .putInt(KEY_BOOT_COUNT, bootCount)
            .apply()
        showCaptureNotification()
        AppFileLogger.info("TrafficCapture", "User enabled metadata-only packet header capture using iptables LOG rules.")
        return output.ifBlank { "iptables metadata capture enabled for IPv4/IPv6 INPUT and OUTPUT." }
    }

    suspend fun disable(): String {
        // The Settings UI prevents disabling the root switch while capture is active, so cleanup remains available.
        require(root.enabled) { "Re-enable Device Root (SU) to remove Oreshnik's traffic-capture iptables rules." }
        val output = root.executeCancellable(STOP_SCRIPT, 45000)
        prefs.edit().putBoolean(KEY_ENABLED, false).remove(KEY_STARTED_AT).remove(KEY_BOOT_COUNT).apply()
        notifications.cancel(NOTIFICATION_ID)
        AppFileLogger.info("TrafficCapture", "User stopped metadata-only packet capture and removed Oreshnik iptables rules.")
        return output.ifBlank { "Oreshnik packet-header capture rules removed." }
    }

    suspend fun read(): String {
        require(isEnabled()) { "Traffic capture is disabled. Enable it explicitly in Add to chat > Use VPN/Proxy & Capture Traffic first." }
        require(root.enabled) { "Device Root (SU) is no longer enabled; enable it to read capture metadata." }
        val details = root.executeCancellable(READ_SCRIPT, 30000)
        val startedAt = prefs.getLong(KEY_STARTED_AT, 0L)
        return buildString {
            appendLine("Oreshnik traffic capture · metadata only")
            appendLine("Capture enabled: yes")
            appendLine("Started: " + if (startedAt > 0L) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", java.util.Locale.getDefault()).format(java.util.Date(startedAt)) else "unknown")
            appendLine("Capture scope: this Android device's IPv4/IPv6 INPUT and OUTPUT packet headers.")
            appendLine("Captured fields: source/destination IP, protocol, source/destination ports where available, TCP flags and iptables counters.")
            appendLine("Payload capture: OFF. No HTTP/TLS bodies, credentials, cookies or message contents are collected.")
            appendLine()
            append(details.take(22000))
            appendLine()
            appendLine("Note: kernel log buffers rotate. Read or export a capture summary before the buffer overwrites older entries.")
        }
    }

    private fun showCaptureNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Traffic capture", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            app, 744, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_remix_logo)
            .setContentTitle("Oreshnik traffic capture is active")
            .setContentText("Packet headers and counters only · no payload content")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
        runCatching { notifications.notify(NOTIFICATION_ID, notification) }
    }

    companion object {
        private const val PREFS = "oreshnik_traffic_capture"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_STARTED_AT = "started_at"
        private const val KEY_BOOT_COUNT = "boot_count"
        private const val CHANNEL_ID = "oreshnik_traffic_capture"
        private const val NOTIFICATION_ID = 53022
        private const val CHAIN = "ORESHNIK_CAPTURE"

        private val START_SCRIPT = """
            set -e
            FOUND=0
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              FOUND=1
              "${'$'}IPT" -N $CHAIN 2>/dev/null || "${'$'}IPT" -F $CHAIN
              "${'$'}IPT" -F $CHAIN
              "${'$'}IPT" -A $CHAIN -p tcp -m limit --limit 8/second --limit-burst 30 -j LOG --log-prefix "ORESHNIK_CAPTURE TCP " --log-level 6
              "${'$'}IPT" -A $CHAIN -p udp -m limit --limit 8/second --limit-burst 30 -j LOG --log-prefix "ORESHNIK_CAPTURE UDP " --log-level 6
              "${'$'}IPT" -A $CHAIN -p icmp -m limit --limit 4/second --limit-burst 12 -j LOG --log-prefix "ORESHNIK_CAPTURE ICMP " --log-level 6
              "${'$'}IPT" -A $CHAIN -j RETURN
              "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null || "${'$'}IPT" -I OUTPUT 1 -j $CHAIN
              "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null || "${'$'}IPT" -I INPUT 1 -j $CHAIN
            done
            [ "${'$'}FOUND" -eq 1 ] || { echo "Neither iptables nor ip6tables is available on this rooted device." >&2; exit 1; }
            echo "Oreshnik metadata capture attached to available IPv4/IPv6 INPUT and OUTPUT chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik metadata capture rules removed."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- IPv4 capture counters ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            echo "---- IPv6 capture counters ----"
            ip6tables -nvxL $CHAIN 2>/dev/null || true
            echo "---- Recent packet headers (kernel ring buffer) ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 100) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 100) || true
        """.trimIndent()
    }
}
