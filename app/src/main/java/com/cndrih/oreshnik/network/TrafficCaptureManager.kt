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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Opt-in rooted traffic inspector.
 *
 * The metadata path logs IPv4/IPv6 INPUT, OUTPUT and FORWARD headers with UID where the kernel
 * provides it. If tcpdump is installed, a bounded 2 x 4 MiB ring captures packet snapshots on
 * all visible interfaces; tcpdump decodes DNS and TLS handshake metadata and prints plaintext
 * HTTP bytes for inspection. TLS application data remains encrypted without a user-trusted MITM
 * certificate, and certificate pinning/QUIC protections are not bypassed.
 *
 * Packet snapshots live in /data/local/tmp and are rotated on the next capture start. They are
 * not copied into the app diagnostic log. The AI reader redacts common credential fields and
 * caps each response before exposing it to the selected model.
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
        if (bootChanged()) {
            prefs.edit().putBoolean(KEY_ENABLED, false)
                .putBoolean(KEY_HAS_CAPTURE, false)
                .putBoolean(KEY_HAS_TCPDUMP, false)
                .remove(KEY_STARTED_AT)
                .remove(KEY_BOOT_COUNT)
                .apply()
            notifications.cancel(NOTIFICATION_ID)
            AppFileLogger.info("TrafficCapture", "Cleared stale capture state after Android reboot; capture must be enabled again.")
            return false
        }
        return true
    }

    /** True while a current-boot capture snapshot is available, including after the switch is stopped. */
    fun hasRecentCapture(): Boolean {
        if (bootChanged()) {
            prefs.edit().putBoolean(KEY_ENABLED, false)
                .putBoolean(KEY_HAS_CAPTURE, false)
                .putBoolean(KEY_HAS_TCPDUMP, false)
                .remove(KEY_STARTED_AT)
                .remove(KEY_BOOT_COUNT)
                .apply()
            return false
        }
        return prefs.getBoolean(KEY_HAS_CAPTURE, false)
    }

    fun hasDeepCapture(): Boolean = hasRecentCapture() && prefs.getBoolean(KEY_HAS_TCPDUMP, false)

    private fun currentBootCount(): Int = runCatching {
        Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    private fun bootChanged(): Boolean {
        val saved = prefs.getInt(KEY_BOOT_COUNT, -1)
        val current = currentBootCount()
        return saved >= 0 && current >= 0 && saved != current
    }

    suspend fun enable(): String {
        require(root.enabled) { "Enable Device Root (SU) in Settings before starting traffic inspection." }
        return try {
            val output = root.executeScriptCancellable(START_SCRIPT, 45000)
            val tcpdumpAvailable = output.contains("DEEP_CAPTURE=ON")
            val bootCount = currentBootCount()
            prefs.edit()
                .putBoolean(KEY_ENABLED, true)
                .putBoolean(KEY_HAS_CAPTURE, true)
                .putBoolean(KEY_HAS_TCPDUMP, tcpdumpAvailable)
                .putLong(KEY_STARTED_AT, System.currentTimeMillis())
                .putInt(KEY_BOOT_COUNT, bootCount)
                .apply()
            showCaptureNotification(tcpdumpAvailable)
            AppFileLogger.info(
                "TrafficCapture",
                "User enabled traffic inspection; tcpdump=${if (tcpdumpAvailable) "available" else "unavailable"}, interfaces=any, direction=INPUT/OUTPUT/FORWARD."
            )
            output
        } catch (error: Exception) {
            AppFileLogger.error("TrafficCapture", "Failed to start root traffic inspection; attempting rollback.", error)
            runCatching { root.executeScriptCancellable(STOP_SCRIPT, 20000) }
                .onFailure { cleanupError -> AppFileLogger.error("TrafficCapture", "Capture rollback failed", cleanupError) }
            throw error
        }
    }

    suspend fun disable(): String {
        require(root.enabled) { "Re-enable Device Root (SU) to stop tcpdump and remove Oreshnik's iptables rules." }
        return try {
            val output = root.executeScriptCancellable(STOP_SCRIPT, 45000)
            prefs.edit().putBoolean(KEY_ENABLED, false).remove(KEY_STARTED_AT).apply()
            notifications.cancel(NOTIFICATION_ID)
            AppFileLogger.info("TrafficCapture", "User stopped traffic inspection; bounded packet snapshots retained until next start/reboot for AI review.")
            output
        } catch (error: Exception) {
            AppFileLogger.error("TrafficCapture", "Failed to stop traffic inspection or remove Oreshnik iptables rules.", error)
            throw error
        }
    }

    suspend fun listApps(): String {
        require(root.enabled) { "Device Root (SU) is required to read the Android package UID inventory." }
        return try {
            root.executeCancellable("cmd package list packages -U 2>/dev/null | sort | head -n 600")
                .also { AppFileLogger.info("TrafficCapture", "Read installed package-to-UID inventory for traffic correlation.") }
        } catch (error: Exception) {
            AppFileLogger.error("TrafficCapture", "Could not read package UID inventory.", error)
            throw error
        }
    }

    suspend fun read(): String {
        require(isEnabled() || hasRecentCapture()) {
            "No recent traffic capture is available. Start capture from Add to chat → Use VPN/Proxy & Capture Traffic first."
        }
        require(root.enabled) { "Device Root (SU) is no longer enabled; enable it to read traffic capture results." }
        return try {
            val raw = root.executeScriptCancellable(READ_SCRIPT, 45000, sensitiveOutput = true)
            val start = prefs.getLong(KEY_STARTED_AT, 0L)
            val active = isEnabled()
            val deep = hasDeepCapture()
            val sanitized = redactSensitiveTraffic(raw).take(MAX_MODEL_OUTPUT_CHARS)
            buildString {
                appendLine("Oreshnik traffic inspection")
                appendLine("Capture state: ${if (active) "active" else "stopped; recent snapshot"}")
                appendLine("Started: " + if (start > 0L) SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date(start)) else "previous session / unknown")
                appendLine("Directions: outgoing OUTPUT, incoming INPUT, and forwarded FORWARD traffic where the Android kernel/interface exposes it.")
                appendLine("App attribution: use package-to-UID inventory, UID-tagged iptables logs, live socket/process ownership and conntrack tuples where Android exposes them.")
                appendLine("Correlation caveat: tcpdump PCAP is interface-wide and does not itself store Android package UIDs. Correlate UID logs with local/remote IP:port and timestamps; report uncertainty when multiple apps share a destination.")
                appendLine("Hotspot: forwarded client traffic can appear when tether traffic traverses a root-visible FORWARD chain/interface. Hotspot client identities may not be available on every OEM build.")
                appendLine("Packet decoding: ${if (deep) "tcpdump packet snapshot available (root-only rotating ring capped at 8 MiB, snap length 16 KiB)" else "iptables header logs only; tcpdump was not present when capture started"}")
                appendLine("Decoded when visible: DNS queries/responses, destination IPs, ports, protocols, TCP flags, TLS/SSL ClientHello SNI/ALPN/version and certificate-handshake metadata, plus plaintext HTTP methods/URLs/headers/body snippets.")
                appendLine("Encryption: TLS/SSL application data, HTTPS headers/bodies, HTTP/2 over TLS, QUIC/HTTP3 and other encrypted payloads remain ciphertext. No CA is silently installed; no certificate pinning or encryption is bypassed.")
                appendLine("Credential handling: Authorization, Proxy-Authorization, Cookie, Set-Cookie, bearer tokens, API keys and common JSON/form password/token fields are redacted before model delivery. Plaintext bodies can still contain personal information.")
                appendLine("Capture files are stored in a root-only /data/local/tmp directory, never in diagnostic logs, and rotate at 8 MiB.")
                appendLine()
                append(sanitized)
            }
        } catch (error: Exception) {
            AppFileLogger.warn("TrafficCapture", "Unable to read traffic snapshot (${error.javaClass.simpleName}); packet content omitted from diagnostics.")
            throw error
        }
    }

    private fun redactSensitiveTraffic(raw: String): String {
        var safe = raw
            .replace(
                Regex("""(?im)^\s*(Authorization|Proxy-Authorization|Cookie|Set-Cookie|X-Api-Key|Api-Key|X-Auth-Token|X-Access-Token)\s*:\s*[^\r\n]*"""),
                "$1: [REDACTED]"
            )
            .replace(
                Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*"""),
                "$1[REDACTED]"
            )
            .replace(
                Regex("""(?i)([?&](?:access_token|refresh_token|token|api[_-]?key|client_secret|password|passwd|secret)=)[^&\s]+"""),
                "$1[REDACTED]"
            )
            .replace(
                Regex("""(?i)(["']?(?:password|passwd|passcode|pin|otp|token|access_token|refresh_token|api[_-]?key|client_secret|secret)["']?\s*[:=]\s*["']?)[^"'&,}\s]+"""),
                "$1[REDACTED]"
            )
        if (safe.length > MAX_MODEL_OUTPUT_CHARS) safe = safe.take(MAX_MODEL_OUTPUT_CHARS) + "\n[Capture output truncated at the safe model-context limit.]"
        return safe
    }

    private fun showCaptureNotification(tcpdumpAvailable: Boolean) {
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
            .setContentTitle("Oreshnik traffic inspection is active")
            .setContentText(
                if (tcpdumpAvailable) "Packet snapshots + headers · TLS payloads remain encrypted"
                else "Packet headers and counters only · install tcpdump for protocol decoding"
            )
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
        runCatching { notifications.notify(NOTIFICATION_ID, notification) }
            .onFailure { AppFileLogger.error("TrafficCapture", "Could not publish capture notification", it) }
    }

    companion object {
        private const val PREFS = "oreshnik_traffic_capture"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_HAS_CAPTURE = "has_capture"
        private const val KEY_HAS_TCPDUMP = "has_tcpdump"
        private const val KEY_STARTED_AT = "started_at"
        private const val KEY_BOOT_COUNT = "boot_count"
        private const val CHANNEL_ID = "oreshnik_traffic_capture"
        private const val NOTIFICATION_ID = 53022
        private const val CHAIN = "ORESHNIK_CAPTURE"
        private const val CAPTURE_DIR = "/data/local/tmp/oreshnik-traffic"
        private const val CAPTURE_BASE = "$CAPTURE_DIR/capture.pcap"
        private const val PID_FILE = "$CAPTURE_DIR/tcpdump.pid"
        private const val MAX_MODEL_OUTPUT_CHARS = 28000

        private val START_SCRIPT = """
            # Do not use "set -e": Android OEM iptables builds often reject optional
            # LOG extensions or unsupported chains. Probe each capability and fail only
            # when no capture hook can actually be attached.
            FOUND=0
            HOOKS=0
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              FOUND=1
              "${'$'}IPT" -N $CHAIN 2>/dev/null || "${'$'}IPT" -F $CHAIN
              "${'$'}IPT" -F $CHAIN
              "${'$'}IPT" -A $CHAIN -p tcp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE TCP " --log-uid --log-level 6 2>/dev/null || \
                "${'$'}IPT" -A $CHAIN -p tcp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE TCP " --log-level 6
              "${'$'}IPT" -A $CHAIN -p udp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE UDP " --log-uid --log-level 6 2>/dev/null || \
                "${'$'}IPT" -A $CHAIN -p udp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE UDP " --log-level 6
              "${'$'}IPT" -A $CHAIN -p icmp -m limit --limit 4/second --limit-burst 12 -j LOG --log-prefix "ORESHNIK_CAPTURE ICMP " --log-uid --log-level 6 2>/dev/null || \
                "${'$'}IPT" -A $CHAIN -p icmp -m limit --limit 4/second --limit-burst 12 -j LOG --log-prefix "ORESHNIK_CAPTURE ICMP " --log-level 6
              "${'$'}IPT" -A $CHAIN -j RETURN
              "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null || "${'$'}IPT" -I OUTPUT 1 -j $CHAIN
              "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null || "${'$'}IPT" -I INPUT 1 -j $CHAIN
              "${'
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed; iptables metadata capture remains active)"
            fi
            echo "Oreshnik capture attached to available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
              PID=$(cat $PID_FILE 2>/dev/null || true)
              case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
              rm -f $PID_FILE
            fi
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -tunap 2>/dev/null | head -n 180) || (netstat -tunap 2>/dev/null | head -n 180) || true
            echo "---- Conntrack table (best effort; original and reply tuples) ----"
            (conntrack -L -o extended 2>/dev/null | head -n 180) || true
            echo "---- Interface counters ----"
            (ip -s link 2>/dev/null | head -n 160) || true
            echo "---- Recent packet-header logs with UID annotations ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) || true
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              for FILE in "${CAPTURE_BASE}0" "${CAPTURE_BASE}1"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tcpdump is unavailable; only iptables header metadata is available."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}IPT" -C FORWARD -j $CHAIN 2>/dev/null || "${'
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed; iptables metadata capture remains active)"
            fi
            echo "Oreshnik capture attached to available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
              PID=$(cat $PID_FILE 2>/dev/null || true)
              case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
              rm -f $PID_FILE
            fi
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -tunap 2>/dev/null | head -n 180) || (netstat -tunap 2>/dev/null | head -n 180) || true
            echo "---- Conntrack table (best effort; original and reply tuples) ----"
            (conntrack -L -o extended 2>/dev/null | head -n 180) || true
            echo "---- Interface counters ----"
            (ip -s link 2>/dev/null | head -n 160) || true
            echo "---- Recent packet-header logs with UID annotations ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) || true
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              for FILE in "${CAPTURE_BASE}0" "${CAPTURE_BASE}1"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tcpdump is unavailable; only iptables header metadata is available."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}IPT" -I FORWARD 1 -j $CHAIN
              "${'
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed; iptables metadata capture remains active)"
            fi
            echo "Oreshnik capture attached to available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
              PID=$(cat $PID_FILE 2>/dev/null || true)
              case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
              rm -f $PID_FILE
            fi
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -tunap 2>/dev/null | head -n 180) || (netstat -tunap 2>/dev/null | head -n 180) || true
            echo "---- Conntrack table (best effort; original and reply tuples) ----"
            (conntrack -L -o extended 2>/dev/null | head -n 180) || true
            echo "---- Interface counters ----"
            (ip -s link 2>/dev/null | head -n 160) || true
            echo "---- Recent packet-header logs with UID annotations ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) || true
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              for FILE in "${CAPTURE_BASE}0" "${CAPTURE_BASE}1"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tcpdump is unavailable; only iptables header metadata is available."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}IPT" -C OUTPUT -j $CHAIN 2>/dev/null && HOOKS=$((HOOKS + 1))
              "${'
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed; iptables metadata capture remains active)"
            fi
            echo "Oreshnik capture attached to available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
              PID=$(cat $PID_FILE 2>/dev/null || true)
              case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
              rm -f $PID_FILE
            fi
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -tunap 2>/dev/null | head -n 180) || (netstat -tunap 2>/dev/null | head -n 180) || true
            echo "---- Conntrack table (best effort; original and reply tuples) ----"
            (conntrack -L -o extended 2>/dev/null | head -n 180) || true
            echo "---- Interface counters ----"
            (ip -s link 2>/dev/null | head -n 160) || true
            echo "---- Recent packet-header logs with UID annotations ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) || true
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              for FILE in "${CAPTURE_BASE}0" "${CAPTURE_BASE}1"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tcpdump is unavailable; only iptables header metadata is available."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}IPT" -C INPUT -j $CHAIN 2>/dev/null && HOOKS=$((HOOKS + 1))
              "${'
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed; iptables metadata capture remains active)"
            fi
            echo "Oreshnik capture attached to available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
              PID=$(cat $PID_FILE 2>/dev/null || true)
              case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
              rm -f $PID_FILE
            fi
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -tunap 2>/dev/null | head -n 180) || (netstat -tunap 2>/dev/null | head -n 180) || true
            echo "---- Conntrack table (best effort; original and reply tuples) ----"
            (conntrack -L -o extended 2>/dev/null | head -n 180) || true
            echo "---- Interface counters ----"
            (ip -s link 2>/dev/null | head -n 160) || true
            echo "---- Recent packet-header logs with UID annotations ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) || true
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              for FILE in "${CAPTURE_BASE}0" "${CAPTURE_BASE}1"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tcpdump is unavailable; only iptables header metadata is available."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}IPT" -C FORWARD -j $CHAIN 2>/dev/null && HOOKS=$((HOOKS + 1))
            done
            [ "${'
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed; iptables metadata capture remains active)"
            fi
            echo "Oreshnik capture attached to available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
              PID=$(cat $PID_FILE 2>/dev/null || true)
              case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
              rm -f $PID_FILE
            fi
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -tunap 2>/dev/null | head -n 180) || (netstat -tunap 2>/dev/null | head -n 180) || true
            echo "---- Conntrack table (best effort; original and reply tuples) ----"
            (conntrack -L -o extended 2>/dev/null | head -n 180) || true
            echo "---- Interface counters ----"
            (ip -s link 2>/dev/null | head -n 160) || true
            echo "---- Recent packet-header logs with UID annotations ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) || true
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              for FILE in "${CAPTURE_BASE}0" "${CAPTURE_BASE}1"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tcpdump is unavailable; only iptables header metadata is available."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}FOUND" -eq 1 ] || { echo "Neither iptables nor ip6tables is available on this rooted device." >&2; exit 1; }
            [ "${'
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed; iptables metadata capture remains active)"
            fi
            echo "Oreshnik capture attached to available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
              PID=$(cat $PID_FILE 2>/dev/null || true)
              case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
              rm -f $PID_FILE
            fi
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -tunap 2>/dev/null | head -n 180) || (netstat -tunap 2>/dev/null | head -n 180) || true
            echo "---- Conntrack table (best effort; original and reply tuples) ----"
            (conntrack -L -o extended 2>/dev/null | head -n 180) || true
            echo "---- Interface counters ----"
            (ip -s link 2>/dev/null | head -n 160) || true
            echo "---- Recent packet-header logs with UID annotations ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) || true
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              for FILE in "${CAPTURE_BASE}0" "${CAPTURE_BASE}1"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tcpdump is unavailable; only iptables header metadata is available."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}HOOKS" -gt 0 ] || { echo "iptables/ip6tables exists, but Oreshnik could not attach any INPUT/OUTPUT/FORWARD capture hook. Check root policy and kernel firewall support." >&2; exit 1; }

            mkdir -p $CAPTURE_DIR
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed; iptables metadata capture remains active)"
            fi
            echo "Oreshnik capture attached to available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
              PID=$(cat $PID_FILE 2>/dev/null || true)
              case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
              rm -f $PID_FILE
            fi
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -tunap 2>/dev/null | head -n 180) || (netstat -tunap 2>/dev/null | head -n 180) || true
            echo "---- Conntrack table (best effort; original and reply tuples) ----"
            (conntrack -L -o extended 2>/dev/null | head -n 180) || true
            echo "---- Interface counters ----"
            (ip -s link 2>/dev/null | head -n 160) || true
            echo "---- Recent packet-header logs with UID annotations ----"
            (dmesg 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) ||
              (logcat -d -b kernel 2>/dev/null | grep 'ORESHNIK_CAPTURE' | tail -n 160) || true
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              for FILE in "${CAPTURE_BASE}0" "${CAPTURE_BASE}1"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tcpdump is unavailable; only iptables header metadata is available."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
