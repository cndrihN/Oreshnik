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
                .putBoolean(KEY_HAS_HEADER_CAPTURE, false)
                .putBoolean(KEY_HAS_EVENT_LOG, false)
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
                .putBoolean(KEY_HAS_HEADER_CAPTURE, false)
                .remove(KEY_STARTED_AT)
                .remove(KEY_BOOT_COUNT)
                .apply()
            return false
        }
        return prefs.getBoolean(KEY_HAS_CAPTURE, false)
    }

    fun hasDeepCapture(): Boolean = hasRecentCapture() && prefs.getBoolean(KEY_HAS_TCPDUMP, false)

    fun hasHeaderCapture(): Boolean = hasRecentCapture() && prefs.getBoolean(KEY_HAS_HEADER_CAPTURE, false)

    /** True when bounded, timestamped tcpdump packet-event summaries were captured. */
    fun hasEventLog(): Boolean = hasRecentCapture() && prefs.getBoolean(KEY_HAS_EVENT_LOG, false)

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
            val headerCaptureAvailable = output.contains("HEADER_CAPTURE=ON")
            val eventLogAvailable = output.contains("EVENT_LOG_CAPTURE=ON")
            val bootCount = currentBootCount()
            prefs.edit()
                .putBoolean(KEY_ENABLED, true)
                .putBoolean(KEY_HAS_CAPTURE, true)
                .putBoolean(KEY_HAS_TCPDUMP, tcpdumpAvailable)
                .putBoolean(KEY_HAS_HEADER_CAPTURE, headerCaptureAvailable)
                .putBoolean(KEY_HAS_EVENT_LOG, eventLogAvailable)
                .putLong(KEY_STARTED_AT, System.currentTimeMillis())
                .putInt(KEY_BOOT_COUNT, bootCount)
                .apply()
            showCaptureNotification(tcpdumpAvailable, headerCaptureAvailable, eventLogAvailable)
            AppFileLogger.info(
                "TrafficCapture",
                "User enabled traffic inspection; tcpdump=${if (tcpdumpAvailable) "available" else "unavailable"}, packetEvents=${if (eventLogAvailable) "available" else "unavailable"}, iptablesHeaders=${if (headerCaptureAvailable) "available" else "unavailable"}, interfaces=any, direction=INPUT/OUTPUT/FORWARD."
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
            val headerCapture = hasHeaderCapture()
            val eventLog = hasEventLog()
            val sanitized = TrafficCaptureRedactor.redact(raw, MAX_MODEL_OUTPUT_CHARS)
            buildString {
                appendLine("Oreshnik traffic inspection")
                appendLine("Capture state: ${if (active) "active" else "stopped; recent snapshot"}")
                appendLine("Started: " + if (start > 0L) SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date(start)) else "previous session / unknown")
                appendLine("Directions: outgoing OUTPUT, incoming INPUT, and forwarded FORWARD traffic where the Android kernel/interface exposes it.")
                appendLine(if (eventLog) {
                    "Packet event log: continuous timestamped tcpdump summaries are available in four rotating text files (up to 2 MiB total); text summaries contain packet metadata, not payload bodies."
                } else {
                    "Packet event log: unavailable on this device; check tcpdump and mkfifo support. PCAP/header capture status is reported separately."
                })
                appendLine(if (headerCapture) {
                    "App attribution: kernel packet-header logging is available; use package-to-UID inventory, live sockets, /proc/net socket UID/inode snapshots and conntrack tuples where exposed. The kernel may omit packet UID fields."
                } else {
                    "App attribution: this kernel does not expose Oreshnik's prefixed iptables LOG capture. The reader attempts /proc/net socket UID/inode tables plus ss/netstat and conntrack; this is best-effort connection-level correlation only, not per-packet UID attribution."
                })
                appendLine("Socket UID caveat: /proc/net UID/inode values describe sockets visible at read time. Short-lived sockets may be missed, and a shared endpoint can belong to multiple apps.")
                appendLine("Correlation caveat: tcpdump PCAP is interface-wide and does not itself store Android package UIDs. Correlate packet tuples and timestamps with available socket-table and kernel data; report uncertainty when multiple apps share a destination.")
                appendLine("Hotspot: forwarded client traffic can appear when tether traffic traverses a root-visible FORWARD chain/interface. Hotspot client identities may not be available on every OEM build.")
                appendLine("Packet decoding: " + when {
                    deep && hasHeaderCapture() -> "tcpdump packet snapshot plus iptables header logs (root-only rotating ring capped at 8 MiB, snap length 16 KiB)"
                    deep -> "tcpdump packet snapshot available; this kernel does not support Oreshnik's prefixed iptables LOG rules"
                    hasHeaderCapture() -> "iptables header logs only; tcpdump was not present when capture started"
                    else -> "No packet capture snapshot or prefixed iptables header logs were available"
                })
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

    private fun showCaptureNotification(
        tcpdumpAvailable: Boolean,
        headerCaptureAvailable: Boolean,
        eventLogAvailable: Boolean
    ) {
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
                when {
                    tcpdumpAvailable && eventLogAvailable && headerCaptureAvailable -> "PCAP + packet event log + kernel headers · TLS stays encrypted"
                    tcpdumpAvailable && eventLogAvailable -> "PCAP + timestamped event log · TLS stays encrypted"
                    tcpdumpAvailable && headerCaptureAvailable -> "Packet snapshots + kernel headers · TLS stays encrypted"
                    tcpdumpAvailable -> "Packet snapshots active · event log unavailable"
                    headerCaptureAvailable -> "Packet headers and counters only · install tcpdump for protocol decoding"
                    else -> "Capture unavailable · this device lacks supported capture backends"
                }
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
        private const val KEY_HAS_HEADER_CAPTURE = "has_header_capture"
        private const val KEY_HAS_EVENT_LOG = "has_event_log"
        private const val KEY_STARTED_AT = "started_at"
        private const val KEY_BOOT_COUNT = "boot_count"
        private const val CHANNEL_ID = "oreshnik_traffic_capture"
        private const val NOTIFICATION_ID = 53022
        private const val CHAIN = "ORESHNIK_CAPTURE"
        private const val CAPTURE_DIR = "/data/local/tmp/oreshnik-traffic"
        private const val CAPTURE_BASE = "$CAPTURE_DIR/capture.pcap"
        private const val PID_FILE = "$CAPTURE_DIR/tcpdump.pid"
        private const val EVENT_BASE = "$CAPTURE_DIR/events.log"
        private const val EVENT_FIFO = "$CAPTURE_DIR/events.pipe"
        private const val EVENT_PID_FILE = "$CAPTURE_DIR/events-tcpdump.pid"
        private const val EVENT_LOGGER_PID_FILE = "$CAPTURE_DIR/events-logger.pid"
        private const val MAX_MODEL_OUTPUT_CHARS = 28000

        private val START_SCRIPT = """
            set -e
            FOUND=0
            HEADER_FAMILIES=0

            add_capture_log_rules() {
              IPT_BIN="${'$'}1"
              ICMP_PROTO="${'$'}2"
              "${'$'}IPT_BIN" -A $CHAIN -p tcp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE TCP " --log-uid --log-level 6 2>/dev/null ||
                "${'$'}IPT_BIN" -A $CHAIN -p tcp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE TCP " --log-level 6 2>/dev/null || return 1
              "${'$'}IPT_BIN" -A $CHAIN -p udp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE UDP " --log-uid --log-level 6 2>/dev/null ||
                "${'$'}IPT_BIN" -A $CHAIN -p udp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE UDP " --log-level 6 2>/dev/null || return 1
              "${'$'}IPT_BIN" -A $CHAIN -p "${'$'}ICMP_PROTO" -m limit --limit 4/second --limit-burst 12 -j LOG --log-prefix "ORESHNIK_CAPTURE ICMP " --log-uid --log-level 6 2>/dev/null ||
                "${'$'}IPT_BIN" -A $CHAIN -p "${'$'}ICMP_PROTO" -m limit --limit 4/second --limit-burst 12 -j LOG --log-prefix "ORESHNIK_CAPTURE ICMP " --log-level 6 2>/dev/null || return 1
              return 0
            }

            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              FOUND=1
              "${'$'}IPT" -N $CHAIN 2>/dev/null || "${'$'}IPT" -F $CHAIN
              "${'$'}IPT" -F $CHAIN
              if [ "${'$'}IPT" = "ip6tables" ]; then ICMP_PROTO=icmpv6; else ICMP_PROTO=icmp; fi

              # Some OEM legacy iptables builds omit the LOG prefix option or LOG extension.
              # Treat that as a per-family capability gap instead of aborting all capture.
              if add_capture_log_rules "${'$'}IPT" "${'$'}ICMP_PROTO"; then
                HEADER_FAMILIES=$((HEADER_FAMILIES + 1))
              else
                "${'$'}IPT" -F $CHAIN
                echo "HEADER_CAPTURE_FAMILY_OFF=${'$'}IPT (LOG prefix unsupported)"
              fi

              "${'$'}IPT" -A $CHAIN -j RETURN
              "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null || "${'$'}IPT" -I OUTPUT 1 -j $CHAIN
              "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null || "${'$'}IPT" -I INPUT 1 -j $CHAIN
              "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null || "${'$'}IPT" -I FORWARD 1 -j $CHAIN
            done
            [ "${'$'}FOUND" -eq 1 ] || { echo "Neither iptables nor ip6tables is available on this rooted device." >&2; exit 1; }

            mkdir -p $CAPTURE_DIR
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            rm -f "$EVENT_BASE".* "$EVENT_FIFO" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"
            TCPDUMP_OK=0
            EVENT_LOG_OK=0
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}TCPDUMP" ]; then
              # Bounded binary PCAP ring: two 4 MiB files, full packet snapshots.
              nohup "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}TCPDUMP" -i any -n -s 16384 -C 4 -W 2 -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                TCPDUMP_OK=1
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi

              # A second, header-only stream records chronological packet events.
              # The FIFO reader rotates four 512 KiB files, so the text log stays <=2 MiB.
              # Payload bodies are not copied into this text event log; full packets stay in PCAP.
              if command -v mkfifo >/dev/null 2>&1; then
                rm -f "$EVENT_FIFO"
                if mkfifo "$EVENT_FIFO" 2>/dev/null; then
                  nohup sh -c '
                    BASE="${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}1"
                    PIPE="${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}2"
                    MAX_BYTES=524288
                    while IFS= read -r LINE; do
                      printf "%s\\n" "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}LINE" >> "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.0"
                      SIZE=$(wc -c < "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.0" 2>/dev/null || echo 0)
                      if [ "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}SIZE" -ge "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}MAX_BYTES" ]; then
                        rm -f "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.3"
                        [ ! -f "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.2" ] || mv "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.2" "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.3"
                        [ ! -f "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.1" ] || mv "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.1" "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.2"
                        mv "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.0" "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.1"
                        : > "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}{BASE}.0"
                      fi
                    done < "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}PIPE"
                  ' sh "$EVENT_BASE" "$EVENT_FIFO" >/dev/null 2>&1 </dev/null &
                  echo $! > $EVENT_LOGGER_PID_FILE
                  sleep 1
                  # -s 256 records time, endpoints, ports and protocol/header metadata only.
                  nohup "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}TCPDUMP" -i any -n -tttt -vvv -s 256 -l > "$EVENT_FIFO" 2>/dev/null </dev/null &
                  echo $! > $EVENT_PID_FILE
                  sleep 1
                  if kill -0 "$(cat $EVENT_PID_FILE)" 2>/dev/null; then
                    EVENT_LOG_OK=1
                    echo "EVENT_LOG_CAPTURE=ON"
                  else
                    rm -f $EVENT_PID_FILE
                    echo "EVENT_LOG_CAPTURE=OFF (tcpdump event stream failed)"
                  fi
                else
                  echo "EVENT_LOG_CAPTURE=OFF (unable to create event FIFO)"
                fi
              else
                echo "EVENT_LOG_CAPTURE=OFF (mkfifo unavailable)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed)"
              echo "EVENT_LOG_CAPTURE=OFF (tcpdump not installed)"
            fi

            if [ "${'
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
}HEADER_FAMILIES" -gt 0 ]; then
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -eq 0 ] && [ "${'$'}TCPDUMP_OK" -eq 0 ]; then
              echo "No supported capture backend: this kernel lacks prefixed iptables LOG support and tcpdump is unavailable or failed to start." >&2
              exit 1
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
            echo "---- Kernel socket UID and inode snapshots (/proc/net) ----"
            echo "### /proc/net/tcp"
            head -n 60 /proc/net/tcp 2>/dev/null || true
            echo "### /proc/net/tcp6"
            head -n 60 /proc/net/tcp6 2>/dev/null || true
            echo "### /proc/net/udp"
            head -n 60 /proc/net/udp 2>/dev/null || true
            echo "### /proc/net/udp6"
            head -n 60 /proc/net/udp6 2>/dev/null || true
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
