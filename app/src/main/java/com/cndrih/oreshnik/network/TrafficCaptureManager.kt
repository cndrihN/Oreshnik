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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Parse the root-readable `cmd package list packages -U` output into UID -> package names.
 * The same mapping is used to label aggregate Android NetworkStatsManager UID buckets.
 */
internal fun parseTrafficPackageUidInventory(output: String): Map<Int, List<String>> {
    val namesByUid = linkedMapOf<Int, MutableSet<String>>()
    val pattern = Regex("""^package:([A-Za-z0-9_.]+)\s+uid:(\d+)\s*$""")
    output.lineSequence().forEach { line ->
        val match = pattern.find(line.trim()) ?: return@forEach
        val packageName = match.groupValues[1]
        val uid = match.groupValues[2].toIntOrNull() ?: return@forEach
        namesByUid.getOrPut(uid) { linkedSetOf() }.add(packageName)
    }
    return namesByUid.mapValues { it.value.sorted() }
}

/**
 * Opt-in rooted traffic inspector.
 *
 * The opt-in root path captures IPv4/IPv6 INPUT, OUTPUT and FORWARD metadata, plus packet
 * snapshots on interfaces visible to the root shell. PCAP and packet-event text rings have
 * user-configurable, validated retention limits. Kernel packet UID tags, socket ownership,
 * Android per-UID accounting and eBPF/netd visibility are reported separately where exposed.
 * DNS and visible TLS ClientHello metadata can be decoded; plaintext HTTP may be visible.
 * TLS application data remains encrypted. No CA is installed and no pinning/QUIC protection
 * is bypassed.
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
                .putBoolean(KEY_HAS_PACKET_UID, false)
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
                .putBoolean(KEY_HAS_EVENT_LOG, false)
                .putBoolean(KEY_HAS_PACKET_UID, false)
                .remove(KEY_STARTED_AT)
                .remove(KEY_BOOT_COUNT)
                .apply()
            return false
        }
        return prefs.getBoolean(KEY_HAS_CAPTURE, false)
    }

    fun hasDeepCapture(): Boolean = hasRecentCapture() && prefs.getBoolean(KEY_HAS_TCPDUMP, false)

    fun hasHeaderCapture(): Boolean = hasRecentCapture() && prefs.getBoolean(KEY_HAS_HEADER_CAPTURE, false)
    fun hasEventLog(): Boolean = hasRecentCapture() && prefs.getBoolean(KEY_HAS_EVENT_LOG, false)
    fun hasPacketUidCapture(): Boolean = hasRecentCapture() && prefs.getBoolean(KEY_HAS_PACKET_UID, false)

    fun captureLimits(): TrafficCaptureLimits = TrafficCaptureLimits(
        pcapFileMiB = prefs.getInt(KEY_PCAP_FILE_MIB, TrafficCaptureLimits.DEFAULT.pcapFileMiB),
        pcapFileCount = prefs.getInt(KEY_PCAP_FILE_COUNT, TrafficCaptureLimits.DEFAULT.pcapFileCount),
        eventFileMiB = prefs.getInt(KEY_EVENT_FILE_MIB, TrafficCaptureLimits.DEFAULT.eventFileMiB),
        eventFileCount = prefs.getInt(KEY_EVENT_FILE_COUNT, TrafficCaptureLimits.DEFAULT.eventFileCount)
    )

    fun updateCaptureLimits(limits: TrafficCaptureLimits) {
        prefs.edit()
            .putInt(KEY_PCAP_FILE_MIB, limits.pcapFileMiB)
            .putInt(KEY_PCAP_FILE_COUNT, limits.pcapFileCount)
            .putInt(KEY_EVENT_FILE_MIB, limits.eventFileMiB)
            .putInt(KEY_EVENT_FILE_COUNT, limits.eventFileCount)
            .apply()
        AppFileLogger.info("TrafficCapture", "Updated bounded capture retention to ${limits.totalMiB} MiB maximum.")
    }

    fun captureLimitsSummary(): String {
        val limits = captureLimits()
        return "PCAP: ${limits.pcapFileCount} × ${limits.pcapFileMiB} MiB = ${limits.pcapMaxMiB} MiB maximum. " +
            "Packet-event log: ${limits.eventFileCount} × ${limits.eventFileMiB} MiB = ${limits.eventMaxMiB} MiB maximum. " +
            "Combined ring limit: ${limits.totalMiB} MiB."
    }

    /** User-granted special access; optional aggregate per-UID byte statistics fallback. */
    fun hasUsageStatsAccess(): Boolean = runCatching {
        val appOps = app.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
        appOps.checkOpNoThrow(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(),
            app.packageName
        ) == android.app.AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /**
     * UsageStats returns bucketed aggregate UID byte counts, not per-flow or per-domain ownership.
     * The OS may omit partial buckets or deny this source until the user grants Usage Access.
     */
    private suspend fun perAppUsageReport(
        packageNamesByUid: Map<Int, List<String>> = emptyMap()
    ): String = withContext(Dispatchers.IO) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) {
            return@withContext "Android per-app UsageStats: unavailable on this API level."
        }
        if (!hasUsageStatsAccess()) {
            return@withContext "Android per-app aggregate UID byte accounting: not enabled. Grant Oreshnik Usage Access in Android Settings to include this optional source."
        }
        val statsManager = app.getSystemService(android.app.usage.NetworkStatsManager::class.java)
            ?: return@withContext "Android NetworkStatsManager is unavailable."
        val end = System.currentTimeMillis()
        val start = prefs.getLong(KEY_STARTED_AT, 0L).takeIf { it > 0L }
            ?: (end - 24L * 60L * 60L * 1000L)
        val totals = linkedMapOf<Int, LongArray>()
        val errors = mutableListOf<String>()
        for (networkType in intArrayOf(
            android.net.ConnectivityManager.TYPE_WIFI,
            android.net.ConnectivityManager.TYPE_MOBILE
        )) {
            val label = if (networkType == android.net.ConnectivityManager.TYPE_WIFI) "Wi-Fi" else "mobile"
            val stats = try {
                statsManager.querySummary(networkType, null, start, end)
            } catch (failure: Exception) {
                errors += "$label: ${failure.javaClass.simpleName}"
                null
            } ?: continue
            try {
                val bucket = android.app.usage.NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    if (!stats.getNextBucket(bucket)) break
                    val uid = bucket.uid
                    if (uid < 0) continue
                    val bytes = totals.getOrPut(uid) { longArrayOf(0L, 0L) }
                    bytes[0] += bucket.rxBytes.coerceAtLeast(0L)
                    bytes[1] += bucket.txBytes.coerceAtLeast(0L)
                }
            } finally {
                runCatching { stats.close() }
            }
        }
        if (totals.isEmpty()) {
            return@withContext buildString {
                append("Android per-app aggregate UID byte accounting: no buckets returned for the capture interval.")
                if (errors.isNotEmpty()) append(" Network errors: ").append(errors.joinToString())
            }
        }
        buildString {
            appendLine("Android per-app aggregate UID byte accounting (bucketed; not per-flow):")
            appendLine("Interval: $start to $end")
            appendLine("UID | package(s) | received bytes | transmitted bytes")
            totals.entries.sortedByDescending { it.value[0] + it.value[1] }.take(100).forEach { (uid, bytes) ->
                val packages = packageNamesByUid[uid].orEmpty().ifEmpty {
                    app.packageManager.getPackagesForUid(uid).orEmpty().toList()
                }
                append(uid).append(" | ")
                    .append(packages.joinToString(",").ifBlank { "system/shared UID" })
                    .append(" | ").append(bytes[0]).append(" | ").append(bytes[1]).appendLine()
            }
            if (errors.isNotEmpty()) appendLine("Some interfaces did not return stats: ${errors.joinToString()}")
        }
    }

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
            val output = root.executeScriptCancellable(startScript(captureLimits()), 45000)
            val tcpdumpAvailable = output.contains("DEEP_CAPTURE=ON")
            val headerCaptureAvailable = output.contains("HEADER_CAPTURE=ON")
            val eventLogAvailable = output.contains("EVENT_LOG_CAPTURE=ON")
            val packetUidAvailable = output.contains("UID_CAPTURE=ON")
            val bootCount = currentBootCount()
            prefs.edit()
                .putBoolean(KEY_ENABLED, true)
                .putBoolean(KEY_HAS_CAPTURE, true)
                .putBoolean(KEY_HAS_TCPDUMP, tcpdumpAvailable)
                .putBoolean(KEY_HAS_HEADER_CAPTURE, headerCaptureAvailable)
                .putBoolean(KEY_HAS_EVENT_LOG, eventLogAvailable)
                .putBoolean(KEY_HAS_PACKET_UID, packetUidAvailable)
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
            val inventory = root.executeScriptCancellable(APP_INVENTORY_SCRIPT, 30000, sensitiveOutput = true)
            val usage = perAppUsageReport(parseTrafficPackageUidInventory(inventory))
            AppFileLogger.info("TrafficCapture", "Read package UID mapping, Android aggregate usage accounting and current socket ownership.")
            inventory + "\n" + usage
        } catch (error: Exception) {
            AppFileLogger.error("TrafficCapture", "Could not read package UID inventory.", error)
            throw error
        }
    }

    /** Checks granted SU and actual kernel capture facilities; never assumes support from a model name. */
    suspend fun capabilityReport(): String {
        if (!root.enabled) {
            return "Root setting: disabled. Enable Device Root (SU) in Settings and approve Oreshnik in your root manager."
        }
        val rootReport = root.executeScriptCancellable(CAPABILITY_SCRIPT, 30000, sensitiveOutput = true)
        val usageStatus = if (hasUsageStatsAccess()) "Usage Access granted." else "Usage Access not granted (optional Android aggregate per-UID accounting is unavailable)."
        return rootReport + "\nAndroid per-app aggregate UID accounting: " + usageStatus
    }

    /** Actual on-device ring file sizes and filesystem headroom. */
    suspend fun storageReport(): String {
        val limits = captureLimitsSummary()
        if (!root.enabled) {
            return "$limits\nEnable Device Root (SU) to inspect the root-only capture directory."
        }
        val actual = root.executeScriptCancellable(STORAGE_SCRIPT, 20000, sensitiveOutput = true)
        return "$limits\n$actual"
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
            val uidUsage = perAppUsageReport(parseTrafficPackageUidInventory(raw))
            val sanitized = TrafficCaptureRedactor.redact(raw, MAX_MODEL_OUTPUT_CHARS)
            buildString {
                appendLine("Oreshnik traffic inspection")
                appendLine("Capture state: ${if (active) "active" else "stopped; recent snapshot"}")
                appendLine("Started: " + if (start > 0L) SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date(start)) else "previous session / unknown")
                appendLine("Directions: outgoing OUTPUT, incoming INPUT, and forwarded FORWARD traffic where the Android kernel/interface exposes it.")
                appendLine(if (eventLog) "Packet event log: continuous timestamped tcpdump metadata. ${captureLimitsSummary()}" else "Packet event log: unavailable on this device; PCAP/header status is separate.")
                appendLine(if (hasPacketUidCapture()) {
                    "Per-packet UID tags: kernel iptables LOG --log-uid is supported for at least one address family. Coverage is still limited to the supported families/protocol rules and can be rate-limited."
                } else {
                    "Per-packet UID tags: unavailable from the kernel LOG backend. Oreshnik falls back to socket-owner and Android UID accounting correlation."
                })
                appendLine(if (headerCapture) {
                    "App attribution: kernel packet-header logging is available. The reader also checks extended socket UID/inode/process data, package-to-UID inventory, xt_qtaguid, Android netd and eBPF visibility when exposed; per-packet UID fields still depend on the OEM kernel."
                } else {
                    "App attribution: this kernel does not expose Oreshnik's prefixed iptables LOG capture. The reader attempts ss extended UID/inode/process data, /proc/net, xt_qtaguid, Android netd/eBPF visibility and conntrack; this remains best-effort connection/aggregate correlation, not per-packet UID attribution."
                })
                appendLine("Socket UID caveat: ss extended output, /proc/net UID/inode, xt_qtaguid (legacy), netd/eBPF and Android UsageStats UID buckets are independent best-effort sources. UsageStats gives bucketed byte totals, not packet/domain ownership; short-lived sockets and shared UIDs can remain ambiguous.")
                appendLine(uidUsage)
                appendLine("Correlation caveat: tcpdump PCAP is interface-wide and does not itself store Android package UIDs. Correlate packet tuples and timestamps with available socket-table and kernel data; report uncertainty when multiple apps share a destination.")
                appendLine("Hotspot: forwarded client traffic can appear when tether traffic traverses a root-visible FORWARD chain/interface. Hotspot client identities may not be available on every OEM build.")
                appendLine("Packet decoding: " + when {
                    deep && hasHeaderCapture() -> "tcpdump packet snapshot plus iptables header logs (root-only rotating PCAP ring with configured size: ${captureLimits().pcapMaxMiB} MiB, snap length 16 KiB)"
                    deep -> "tcpdump packet snapshot available; this kernel does not support Oreshnik's prefixed iptables LOG rules"
                    eventLog -> "timestamped packet-event metadata only; full PCAP and prefixed iptables header capture are unavailable on this device"
                    hasHeaderCapture() -> "iptables header logs only; tcpdump packet capture was unavailable when capture started"
                    else -> "No packet capture snapshot, packet-event log or prefixed iptables header logs were available"
                })
                appendLine("Decoded when visible: DNS queries/responses, destination IPs, ports, protocols, TCP flags, TLS/SSL ClientHello SNI/ALPN/version and certificate-handshake metadata, plus plaintext HTTP methods/URLs/headers/body snippets.")
                appendLine("Encryption: TLS/SSL application data, HTTPS headers/bodies, HTTP/2 over TLS, QUIC/HTTP3 and other encrypted payloads remain ciphertext. No CA is silently installed; no certificate pinning or encryption is bypassed.")
                appendLine("Credential handling: Authorization, Proxy-Authorization, Cookie, Set-Cookie, bearer tokens, API keys and common JSON/form password/token fields are redacted before model delivery. Plaintext bodies can still contain personal information.")
                appendLine("Capture storage: ${captureLimitsSummary()} Limits are configurable in Add to chat. Files are stored in a root-only /data/local/tmp directory, never in diagnostic logs.")
                appendLine()
                append(sanitized)
            }
        } catch (error: Exception) {
            AppFileLogger.warn("TrafficCapture", "Unable to read traffic snapshot (${error.javaClass.simpleName}); packet content omitted from diagnostics.")
            throw error
        }
    }

    private fun showCaptureNotification(tcpdumpAvailable: Boolean, headerCaptureAvailable: Boolean, eventLogAvailable: Boolean) {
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
                    tcpdumpAvailable && eventLogAvailable -> "PCAP + timestamped packet event log · TLS stays encrypted"
                    tcpdumpAvailable && headerCaptureAvailable -> "Packet snapshots + kernel headers · TLS stays encrypted"
                    tcpdumpAvailable -> "Packet snapshots active · event log unavailable"
                    eventLogAvailable -> "Timestamped packet metadata only · full PCAP and kernel headers unavailable"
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
        private const val KEY_HAS_PACKET_UID = "has_packet_uid"
        private const val KEY_PCAP_FILE_MIB = "pcap_file_mib"
        private const val KEY_PCAP_FILE_COUNT = "pcap_file_count"
        private const val KEY_EVENT_FILE_MIB = "event_file_mib"
        private const val KEY_EVENT_FILE_COUNT = "event_file_count"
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

        private fun startScript(limits: TrafficCaptureLimits): String = START_SCRIPT
            .replace("__PCAP_FILE_MIB__", limits.pcapFileMiB.toString())
            .replace("__PCAP_FILE_COUNT__", limits.pcapFileCount.toString())
            .replace("__EVENT_FILE_BYTES__", limits.eventFileBytes.toString())
            .replace("__EVENT_FILE_COUNT__", limits.eventFileCount.toString())

        private val APP_INVENTORY_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "---- Installed package to Android UID mapping ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 800
            echo "---- Legacy per-UID network accounting (if exposed) ----"
            if [ -r /proc/net/xt_qtaguid/stats ]; then
              head -n 180 /proc/net/xt_qtaguid/stats
            else
              echo "xt_qtaguid is unavailable; modern Android builds may use eBPF/netd accounting."
            fi
            echo "---- Live sockets with UID, inode and process where exposed ----"
            if command -v ss >/dev/null 2>&1; then
              ss -H -tunape 2>/dev/null | head -n 320 || ss -tunap 2>/dev/null | head -n 320 || true
            elif command -v netstat >/dev/null 2>&1; then
              netstat -tunap 2>/dev/null | head -n 320 || true
            else
              echo "ss/netstat unavailable; /proc/net tables are included by the traffic reader."
            fi
        """.trimIndent()

        private val CAPABILITY_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "Oreshnik root traffic-capture capability report"
            echo "---- Superuser identity ----"
            id
            echo "UID=$(id -u 2>/dev/null)"
            echo "---- Android / kernel ----"
            uname -a
            getprop ro.build.version.release 2>/dev/null | sed 's/^/Android release: /'
            getprop ro.build.version.sdk 2>/dev/null | sed 's/^/Android API: /'
            getprop ro.product.manufacturer 2>/dev/null | sed 's/^/OEM: /'
            getprop ro.product.model 2>/dev/null | sed 's/^/Device: /'
            getenforce 2>/dev/null | sed 's/^/SELinux: /' || true
            echo "---- Capture / attribution tools ----"
            for TOOL in su iptables ip6tables nft tcpdump tshark dumpcap ss netstat conntrack ip bpftool busybox; do
              TOOL_PATH=$(command -v "${'$'}TOOL" 2>/dev/null || true)
              if [ -n "${'$'}TOOL_PATH" ]; then echo "${'$'}TOOL: ${'$'}TOOL_PATH"; else echo "${'$'}TOOL: unavailable"; fi
            done
            echo "---- Kernel accounting interfaces ----"
            [ -r /proc/net/xt_qtaguid/stats ] && echo "xt_qtaguid per-UID accounting: available" || echo "xt_qtaguid per-UID accounting: unavailable"
            [ -d /sys/fs/bpf ] && echo "BPF filesystem: mounted" || echo "BPF filesystem: unavailable"
            [ -r /sys/kernel/btf/vmlinux ] && echo "Kernel BTF metadata: available" || echo "Kernel BTF metadata: unavailable"
            [ -d /sys/fs/bpf/netd_shared ] && echo "Android netd BPF maps: visible" || echo "Android netd BPF maps: not visible at standard path"
            [ -r /proc/net/tcp ] && echo "/proc/net TCP socket table: available" || echo "/proc/net TCP socket table: unavailable"
            [ -r /proc/net/udp ] && echo "/proc/net UDP socket table: available" || echo "/proc/net UDP socket table: unavailable"
            echo "---- Root-visible interfaces / firewall ----"
            ip -br link 2>/dev/null | head -n 50 || true
            iptables -V 2>/dev/null || true
            ip6tables -V 2>/dev/null || true
            nft --version 2>/dev/null || true
            echo "---- BPF visibility (read-only; no BPF programs are loaded) ----"
            if command -v bpftool >/dev/null 2>&1; then
              bpftool prog show 2>/dev/null | head -n 80 || true
              bpftool map show 2>/dev/null | head -n 80 || true
            else
              echo "bpftool unavailable; Oreshnik does not assume eBPF per-packet attribution."
            fi
        """.trimIndent()

        private val STORAGE_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "Capture directory: $CAPTURE_DIR"
            mkdir -p "$CAPTURE_DIR"
            chmod 700 "$CAPTURE_DIR" 2>/dev/null || true
            echo "---- Disk usage ----"
            du -sh "$CAPTURE_DIR" 2>/dev/null || true
            echo "---- PCAP and event-ring files ----"
            ls -lh "$CAPTURE_DIR"/capture.pcap* "$CAPTURE_DIR"/events.log.* 2>/dev/null || echo "No capture files currently exist."
            echo "---- Filesystem free space ----"
            df -h "$CAPTURE_DIR" 2>/dev/null | head -n 3 || true
        """.trimIndent()

        private val START_SCRIPT = """
            set -e
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            HEADER_FAMILIES=0
            UID_FAMILIES=0
            OUTPUT_HOOK_FAMILIES=0
            INPUT_HOOK_FAMILIES=0
            FORWARD_HOOK_FAMILIES=0

            add_capture_log_rules() {
              IPT_BIN="${'$'}1"
              ICMP_PROTO="${'$'}2"
              UID_FAMILY_SUPPORTED=1
              if ! "${'$'}IPT_BIN" -A $CHAIN -p tcp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE TCP " --log-uid --log-level 6 2>/dev/null; then
                UID_FAMILY_SUPPORTED=0
                "${'$'}IPT_BIN" -A $CHAIN -p tcp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE TCP " --log-level 6 2>/dev/null || return 1
              fi
              if ! "${'$'}IPT_BIN" -A $CHAIN -p udp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE UDP " --log-uid --log-level 6 2>/dev/null; then
                UID_FAMILY_SUPPORTED=0
                "${'$'}IPT_BIN" -A $CHAIN -p udp -m limit --limit 12/second --limit-burst 40 -j LOG --log-prefix "ORESHNIK_CAPTURE UDP " --log-level 6 2>/dev/null || return 1
              fi
              if ! "${'$'}IPT_BIN" -A $CHAIN -p "${'$'}ICMP_PROTO" -m limit --limit 4/second --limit-burst 12 -j LOG --log-prefix "ORESHNIK_CAPTURE ICMP " --log-uid --log-level 6 2>/dev/null; then
                UID_FAMILY_SUPPORTED=0
                "${'$'}IPT_BIN" -A $CHAIN -p "${'$'}ICMP_PROTO" -m limit --limit 4/second --limit-burst 12 -j LOG --log-prefix "ORESHNIK_CAPTURE ICMP " --log-level 6 2>/dev/null || return 1
              fi
              return 0
            }

            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              # Firewall logging is optional. Keep tcpdump capture working on rooted OEM
              # kernels that expose packet sockets but omit compatible iptables LOG support.
              if ! "${'$'}IPT" -N $CHAIN 2>/dev/null && ! "${'$'}IPT" -F $CHAIN 2>/dev/null; then
                echo "HEADER_CAPTURE_FAMILY_OFF=${'$'}IPT (cannot create or flush capture chain)"
                continue
              fi
              if ! "${'$'}IPT" -F $CHAIN 2>/dev/null; then
                echo "HEADER_CAPTURE_FAMILY_OFF=${'$'}IPT (cannot flush capture chain)"
                continue
              fi
              if [ "${'$'}IPT" = "ip6tables" ]; then ICMP_PROTO=icmpv6; else ICMP_PROTO=icmp; fi

              # Some OEM legacy iptables builds omit the LOG prefix option or LOG extension.
              # Treat that as a per-family capability gap instead of aborting all capture.
              if add_capture_log_rules "${'$'}IPT" "${'$'}ICMP_PROTO"; then
                HEADER_FAMILIES=$((HEADER_FAMILIES + 1))
                if [ "${'$'}UID_FAMILY_SUPPORTED" -eq 1 ]; then UID_FAMILIES=$((UID_FAMILIES + 1)); fi
              else
                "${'$'}IPT" -F $CHAIN 2>/dev/null || true
                echo "HEADER_CAPTURE_FAMILY_OFF=${'$'}IPT (LOG prefix unsupported)"
              fi

              if ! "${'$'}IPT" -A $CHAIN -j RETURN 2>/dev/null; then
                "${'$'}IPT" -F $CHAIN 2>/dev/null || true
                echo "HEADER_CAPTURE_FAMILY_OFF=${'$'}IPT (cannot finish LOG chain)"
                HEADER_FAMILIES=$((HEADER_FAMILIES - 1))
                if [ "${'$'}UID_FAMILY_SUPPORTED" -eq 1 ]; then UID_FAMILIES=$((UID_FAMILIES - 1)); fi
                continue
              fi
              FAMILY_HOOKS=0
              if "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null || "${'$'}IPT" -I OUTPUT 1 -j $CHAIN 2>/dev/null; then
                OUTPUT_HOOK_FAMILIES=$((OUTPUT_HOOK_FAMILIES + 1))
                FAMILY_HOOKS=$((FAMILY_HOOKS + 1))
              fi
              if "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null || "${'$'}IPT" -I INPUT 1 -j $CHAIN 2>/dev/null; then
                INPUT_HOOK_FAMILIES=$((INPUT_HOOK_FAMILIES + 1))
                FAMILY_HOOKS=$((FAMILY_HOOKS + 1))
              fi
              if "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null || "${'$'}IPT" -I FORWARD 1 -j $CHAIN 2>/dev/null; then
                FORWARD_HOOK_FAMILIES=$((FORWARD_HOOK_FAMILIES + 1))
                FAMILY_HOOKS=$((FAMILY_HOOKS + 1))
              fi
              if [ "${'$'}FAMILY_HOOKS" -eq 0 ]; then
                "${'$'}IPT" -F $CHAIN 2>/dev/null || true
                HEADER_FAMILIES=$((HEADER_FAMILIES - 1))
                if [ "${'$'}UID_FAMILY_SUPPORTED" -eq 1 ]; then UID_FAMILIES=$((UID_FAMILIES - 1)); fi
                echo "HEADER_CAPTURE_FAMILY_OFF=${'$'}IPT (no INPUT/OUTPUT/FORWARD hook could be attached)"
              fi
            done
            mkdir -p $CAPTURE_DIR
            chmod 700 $CAPTURE_DIR
            umask 077
            rm -f $CAPTURE_BASE* $PID_FILE "$CAPTURE_DIR/tcpdump.log"
            rm -f "$EVENT_BASE".* "$EVENT_FIFO" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"
            TCPDUMP_OK=0
            EVENT_LOG_OK=0
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TCPDUMP" ]; then
              # User-configured PCAP ring: each file is capped by tcpdump -C MiB, with bounded file count.
              nohup "${'$'}TCPDUMP" -i any -n -s 16384 -C __PCAP_FILE_MIB__m -W __PCAP_FILE_COUNT__ -w $CAPTURE_BASE > "$CAPTURE_DIR/tcpdump.log" 2>&1 </dev/null &
              echo $! > $PID_FILE
              sleep 1
              if kill -0 "$(cat $PID_FILE)" 2>/dev/null; then
                TCPDUMP_OK=1
                echo "DEEP_CAPTURE=ON"
              else
                rm -f $PID_FILE
                echo "DEEP_CAPTURE=OFF (tcpdump failed to start)"
              fi
              # Header-only event stream: user-configured file size and rotation count.
              if command -v mkfifo >/dev/null 2>&1 && mkfifo "$EVENT_FIFO" 2>/dev/null; then
                nohup sh -c '
                  BASE="${'$'}1"; PIPE="${'$'}2"; MAX_BYTES=__EVENT_FILE_BYTES__; MAX_FILES=__EVENT_FILE_COUNT__
                  : > "${'$'}{BASE}.0"
                  while IFS= read -r LINE; do
                    printf "%s\n" "${'$'}LINE" >> "${'$'}{BASE}.0"
                    SIZE=$(wc -c < "${'$'}{BASE}.0" 2>/dev/null || echo 0)
                    if [ "${'$'}SIZE" -ge "${'$'}MAX_BYTES" ]; then
                      INDEX=$((MAX_FILES - 1))
                      while [ "${'$'}INDEX" -gt 0 ]; do
                        PREVIOUS=$((INDEX - 1))
                        [ ! -f "${'$'}{BASE}.${'$'}PREVIOUS" ] || mv "${'$'}{BASE}.${'$'}PREVIOUS" "${'$'}{BASE}.${'$'}INDEX"
                        INDEX="${'$'}PREVIOUS"
                      done
                      : > "${'$'}{BASE}.0"
                    fi
                  done < "${'$'}PIPE"
                ' sh "$EVENT_BASE" "$EVENT_FIFO" >/dev/null 2>&1 </dev/null &
                echo $! > $EVENT_LOGGER_PID_FILE
                sleep 1
                # -s 256 and no -A: records packet metadata without copying application payload.
                nohup "${'$'}TCPDUMP" -i any -n -tttt -vvv -s 256 -l > "$EVENT_FIFO" 2>/dev/null </dev/null &
                echo $! > $EVENT_PID_FILE
                sleep 1
                if kill -0 "$(cat $EVENT_PID_FILE)" 2>/dev/null; then
                  EVENT_LOG_OK=1
                  echo "EVENT_LOG_CAPTURE=ON"
                else
                  rm -f $EVENT_PID_FILE
                  echo "EVENT_LOG_CAPTURE=OFF (event stream failed)"
                fi
              else
                echo "EVENT_LOG_CAPTURE=OFF (mkfifo unavailable)"
              fi
            else
              echo "DEEP_CAPTURE=OFF (tcpdump not installed)"
              echo "EVENT_LOG_CAPTURE=OFF (tcpdump not installed)"
            fi
            if [ "${'$'}HEADER_FAMILIES" -gt 0 ]; then
              echo "HEADER_CAPTURE=ON"
            else
              echo "HEADER_CAPTURE=OFF (kernel LOG prefix option unavailable)"
            fi
            if [ "${'$'}UID_FAMILIES" -gt 0 ]; then
              echo "UID_CAPTURE=ON"
            else
              echo "UID_CAPTURE=OFF (iptables LOG --log-uid unavailable; use socket/UID accounting fallbacks)"
            fi
            echo "OUTPUT_HOOK_ADDRESS_FAMILIES=${'$'}OUTPUT_HOOK_FAMILIES"
            echo "INPUT_HOOK_ADDRESS_FAMILIES=${'$'}INPUT_HOOK_FAMILIES"
            echo "FORWARD_HOOK_ADDRESS_FAMILIES=${'$'}FORWARD_HOOK_FAMILIES"
            if [ "${'
        """.trimIndent()

        private val STOP_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            for PIDFILE in "$PID_FILE" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"; do
              if [ -f "${'$'}PIDFILE" ]; then
                PID=$(cat "${'$'}PIDFILE" 2>/dev/null || true)
                case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
                rm -f "${'$'}PIDFILE"
              fi
            done
            rm -f "$EVENT_FIFO"
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet and event snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -H -tunape 2>/dev/null | head -n 320) || (ss -tunap 2>/dev/null | head -n 320) || (netstat -tunap 2>/dev/null | head -n 320) || true
            echo "---- Legacy Android per-UID byte accounting (xt_qtaguid) ----"
            if [ -r /proc/net/xt_qtaguid/stats ]; then
              head -n 180 /proc/net/xt_qtaguid/stats
            else
              echo "xt_qtaguid is not exposed on this kernel."
            fi
            echo "---- Android netd per-UID network accounting (best effort) ----"
            dumpsys netstats 2>/dev/null | grep -E 'uid=|uid |UID|iface=' | tail -n 220 || true
            echo "---- eBPF attribution capability (read-only) ----"
            [ -d /sys/fs/bpf ] && echo "BPF filesystem mounted" || echo "BPF filesystem unavailable"
            [ -r /sys/kernel/btf/vmlinux ] && echo "Kernel BTF available" || echo "Kernel BTF unavailable"
            [ -d /sys/fs/bpf/netd_shared ] && ls -la /sys/fs/bpf/netd_shared 2>/dev/null | head -n 80 || true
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
            echo "---- Timestamped packet event log (chronological bounded ring) ----"
            for FILE in "$EVENT_BASE.7" "$EVENT_BASE.6" "$EVENT_BASE.5" "$EVENT_BASE.4" "$EVENT_BASE.3" "$EVENT_BASE.2" "$EVENT_BASE.1" "$EVENT_BASE.0"; do
              [ -f "${'$'}FILE" ] || continue
              echo "### ${'$'}FILE"
              tail -n 100 "${'$'}FILE" 2>/dev/null || true
            done
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TSHARK=$(command -v tshark 2>/dev/null || true)
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TSHARK" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE · visible DNS metadata"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y dns -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e dns.qry.name -e dns.a -e dns.aaaa 2>/dev/null | head -n 180 || true
                echo "### ${'$'}FILE · visible TLS ClientHello metadata (not decrypted application data)"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y 'tls.handshake.type == 1' -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e tcp.srcport -e udp.srcport -e tcp.dstport -e udp.dstport -e tls.handshake.extensions_server_name -e tls.handshake.extensions_alpn_str -e tls.handshake.version 2>/dev/null | head -n 180 || true
              done
            elif [ -n "${'$'}TCPDUMP" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tshark/tcpdump are unavailable; only kernel header and socket metadata can be inspected."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}HEADER_FAMILIES" -eq 0 ] && [ "${'
        """.trimIndent()

        private val STOP_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            for PIDFILE in "$PID_FILE" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"; do
              if [ -f "${'$'}PIDFILE" ]; then
                PID=$(cat "${'$'}PIDFILE" 2>/dev/null || true)
                case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
                rm -f "${'$'}PIDFILE"
              fi
            done
            rm -f "$EVENT_FIFO"
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet and event snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -H -tunape 2>/dev/null | head -n 320) || (ss -tunap 2>/dev/null | head -n 320) || (netstat -tunap 2>/dev/null | head -n 320) || true
            echo "---- Legacy Android per-UID byte accounting (xt_qtaguid) ----"
            if [ -r /proc/net/xt_qtaguid/stats ]; then
              head -n 180 /proc/net/xt_qtaguid/stats
            else
              echo "xt_qtaguid is not exposed on this kernel."
            fi
            echo "---- Android netd per-UID network accounting (best effort) ----"
            dumpsys netstats 2>/dev/null | grep -E 'uid=|uid |UID|iface=' | tail -n 220 || true
            echo "---- eBPF attribution capability (read-only) ----"
            [ -d /sys/fs/bpf ] && echo "BPF filesystem mounted" || echo "BPF filesystem unavailable"
            [ -r /sys/kernel/btf/vmlinux ] && echo "Kernel BTF available" || echo "Kernel BTF unavailable"
            [ -d /sys/fs/bpf/netd_shared ] && ls -la /sys/fs/bpf/netd_shared 2>/dev/null | head -n 80 || true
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
            echo "---- Timestamped packet event log (chronological bounded ring) ----"
            for FILE in "$EVENT_BASE.7" "$EVENT_BASE.6" "$EVENT_BASE.5" "$EVENT_BASE.4" "$EVENT_BASE.3" "$EVENT_BASE.2" "$EVENT_BASE.1" "$EVENT_BASE.0"; do
              [ -f "${'$'}FILE" ] || continue
              echo "### ${'$'}FILE"
              tail -n 100 "${'$'}FILE" 2>/dev/null || true
            done
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TSHARK=$(command -v tshark 2>/dev/null || true)
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TSHARK" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE · visible DNS metadata"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y dns -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e dns.qry.name -e dns.a -e dns.aaaa 2>/dev/null | head -n 180 || true
                echo "### ${'$'}FILE · visible TLS ClientHello metadata (not decrypted application data)"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y 'tls.handshake.type == 1' -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e tcp.srcport -e udp.srcport -e tcp.dstport -e udp.dstport -e tls.handshake.extensions_server_name -e tls.handshake.extensions_alpn_str -e tls.handshake.version 2>/dev/null | head -n 180 || true
              done
            elif [ -n "${'$'}TCPDUMP" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tshark/tcpdump are unavailable; only kernel header and socket metadata can be inspected."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}TCPDUMP_OK" -eq 0 ] && [ "${'
        """.trimIndent()

        private val STOP_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            for PIDFILE in "$PID_FILE" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"; do
              if [ -f "${'$'}PIDFILE" ]; then
                PID=$(cat "${'$'}PIDFILE" 2>/dev/null || true)
                case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
                rm -f "${'$'}PIDFILE"
              fi
            done
            rm -f "$EVENT_FIFO"
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet and event snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -H -tunape 2>/dev/null | head -n 320) || (ss -tunap 2>/dev/null | head -n 320) || (netstat -tunap 2>/dev/null | head -n 320) || true
            echo "---- Legacy Android per-UID byte accounting (xt_qtaguid) ----"
            if [ -r /proc/net/xt_qtaguid/stats ]; then
              head -n 180 /proc/net/xt_qtaguid/stats
            else
              echo "xt_qtaguid is not exposed on this kernel."
            fi
            echo "---- Android netd per-UID network accounting (best effort) ----"
            dumpsys netstats 2>/dev/null | grep -E 'uid=|uid |UID|iface=' | tail -n 220 || true
            echo "---- eBPF attribution capability (read-only) ----"
            [ -d /sys/fs/bpf ] && echo "BPF filesystem mounted" || echo "BPF filesystem unavailable"
            [ -r /sys/kernel/btf/vmlinux ] && echo "Kernel BTF available" || echo "Kernel BTF unavailable"
            [ -d /sys/fs/bpf/netd_shared ] && ls -la /sys/fs/bpf/netd_shared 2>/dev/null | head -n 80 || true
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
            echo "---- Timestamped packet event log (chronological bounded ring) ----"
            for FILE in "$EVENT_BASE.7" "$EVENT_BASE.6" "$EVENT_BASE.5" "$EVENT_BASE.4" "$EVENT_BASE.3" "$EVENT_BASE.2" "$EVENT_BASE.1" "$EVENT_BASE.0"; do
              [ -f "${'$'}FILE" ] || continue
              echo "### ${'$'}FILE"
              tail -n 100 "${'$'}FILE" 2>/dev/null || true
            done
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TSHARK=$(command -v tshark 2>/dev/null || true)
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TSHARK" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE · visible DNS metadata"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y dns -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e dns.qry.name -e dns.a -e dns.aaaa 2>/dev/null | head -n 180 || true
                echo "### ${'$'}FILE · visible TLS ClientHello metadata (not decrypted application data)"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y 'tls.handshake.type == 1' -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e tcp.srcport -e udp.srcport -e tcp.dstport -e udp.dstport -e tls.handshake.extensions_server_name -e tls.handshake.extensions_alpn_str -e tls.handshake.version 2>/dev/null | head -n 180 || true
              done
            elif [ -n "${'$'}TCPDUMP" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tshark/tcpdump are unavailable; only kernel header and socket metadata can be inspected."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}EVENT_LOG_OK" -eq 0 ]; then
              echo "No supported capture backend: kernel LOG, PCAP and the bounded tcpdump event logger are all unavailable." >&2
              exit 1
            fi
            if [ "${'
        """.trimIndent()

        private val STOP_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            for PIDFILE in "$PID_FILE" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"; do
              if [ -f "${'$'}PIDFILE" ]; then
                PID=$(cat "${'$'}PIDFILE" 2>/dev/null || true)
                case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
                rm -f "${'$'}PIDFILE"
              fi
            done
            rm -f "$EVENT_FIFO"
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet and event snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -H -tunape 2>/dev/null | head -n 320) || (ss -tunap 2>/dev/null | head -n 320) || (netstat -tunap 2>/dev/null | head -n 320) || true
            echo "---- Legacy Android per-UID byte accounting (xt_qtaguid) ----"
            if [ -r /proc/net/xt_qtaguid/stats ]; then
              head -n 180 /proc/net/xt_qtaguid/stats
            else
              echo "xt_qtaguid is not exposed on this kernel."
            fi
            echo "---- Android netd per-UID network accounting (best effort) ----"
            dumpsys netstats 2>/dev/null | grep -E 'uid=|uid |UID|iface=' | tail -n 220 || true
            echo "---- eBPF attribution capability (read-only) ----"
            [ -d /sys/fs/bpf ] && echo "BPF filesystem mounted" || echo "BPF filesystem unavailable"
            [ -r /sys/kernel/btf/vmlinux ] && echo "Kernel BTF available" || echo "Kernel BTF unavailable"
            [ -d /sys/fs/bpf/netd_shared ] && ls -la /sys/fs/bpf/netd_shared 2>/dev/null | head -n 80 || true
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
            echo "---- Timestamped packet event log (chronological bounded ring) ----"
            for FILE in "$EVENT_BASE.7" "$EVENT_BASE.6" "$EVENT_BASE.5" "$EVENT_BASE.4" "$EVENT_BASE.3" "$EVENT_BASE.2" "$EVENT_BASE.1" "$EVENT_BASE.0"; do
              [ -f "${'$'}FILE" ] || continue
              echo "### ${'$'}FILE"
              tail -n 100 "${'$'}FILE" 2>/dev/null || true
            done
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TSHARK=$(command -v tshark 2>/dev/null || true)
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TSHARK" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE · visible DNS metadata"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y dns -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e dns.qry.name -e dns.a -e dns.aaaa 2>/dev/null | head -n 180 || true
                echo "### ${'$'}FILE · visible TLS ClientHello metadata (not decrypted application data)"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y 'tls.handshake.type == 1' -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e tcp.srcport -e udp.srcport -e tcp.dstport -e udp.dstport -e tls.handshake.extensions_server_name -e tls.handshake.extensions_alpn_str -e tls.handshake.version 2>/dev/null | head -n 180 || true
              done
            elif [ -n "${'$'}TCPDUMP" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tshark/tcpdump are unavailable; only kernel header and socket metadata can be inspected."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}HEADER_FAMILIES" -eq 0 ] && [ "${'
        """.trimIndent()

        private val STOP_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            for PIDFILE in "$PID_FILE" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"; do
              if [ -f "${'$'}PIDFILE" ]; then
                PID=$(cat "${'$'}PIDFILE" 2>/dev/null || true)
                case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
                rm -f "${'$'}PIDFILE"
              fi
            done
            rm -f "$EVENT_FIFO"
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet and event snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -H -tunape 2>/dev/null | head -n 320) || (ss -tunap 2>/dev/null | head -n 320) || (netstat -tunap 2>/dev/null | head -n 320) || true
            echo "---- Legacy Android per-UID byte accounting (xt_qtaguid) ----"
            if [ -r /proc/net/xt_qtaguid/stats ]; then
              head -n 180 /proc/net/xt_qtaguid/stats
            else
              echo "xt_qtaguid is not exposed on this kernel."
            fi
            echo "---- Android netd per-UID network accounting (best effort) ----"
            dumpsys netstats 2>/dev/null | grep -E 'uid=|uid |UID|iface=' | tail -n 220 || true
            echo "---- eBPF attribution capability (read-only) ----"
            [ -d /sys/fs/bpf ] && echo "BPF filesystem mounted" || echo "BPF filesystem unavailable"
            [ -r /sys/kernel/btf/vmlinux ] && echo "Kernel BTF available" || echo "Kernel BTF unavailable"
            [ -d /sys/fs/bpf/netd_shared ] && ls -la /sys/fs/bpf/netd_shared 2>/dev/null | head -n 80 || true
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
            echo "---- Timestamped packet event log (chronological bounded ring) ----"
            for FILE in "$EVENT_BASE.7" "$EVENT_BASE.6" "$EVENT_BASE.5" "$EVENT_BASE.4" "$EVENT_BASE.3" "$EVENT_BASE.2" "$EVENT_BASE.1" "$EVENT_BASE.0"; do
              [ -f "${'$'}FILE" ] || continue
              echo "### ${'$'}FILE"
              tail -n 100 "${'$'}FILE" 2>/dev/null || true
            done
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TSHARK=$(command -v tshark 2>/dev/null || true)
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TSHARK" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE · visible DNS metadata"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y dns -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e dns.qry.name -e dns.a -e dns.aaaa 2>/dev/null | head -n 180 || true
                echo "### ${'$'}FILE · visible TLS ClientHello metadata (not decrypted application data)"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y 'tls.handshake.type == 1' -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e tcp.srcport -e udp.srcport -e tcp.dstport -e udp.dstport -e tls.handshake.extensions_server_name -e tls.handshake.extensions_alpn_str -e tls.handshake.version 2>/dev/null | head -n 180 || true
              done
            elif [ -n "${'$'}TCPDUMP" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tshark/tcpdump are unavailable; only kernel header and socket metadata can be inspected."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}TCPDUMP_OK" -eq 0 ] && [ "${'
        """.trimIndent()

        private val STOP_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            for PIDFILE in "$PID_FILE" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"; do
              if [ -f "${'$'}PIDFILE" ]; then
                PID=$(cat "${'$'}PIDFILE" 2>/dev/null || true)
                case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
                rm -f "${'$'}PIDFILE"
              fi
            done
            rm -f "$EVENT_FIFO"
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet and event snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -H -tunape 2>/dev/null | head -n 320) || (ss -tunap 2>/dev/null | head -n 320) || (netstat -tunap 2>/dev/null | head -n 320) || true
            echo "---- Legacy Android per-UID byte accounting (xt_qtaguid) ----"
            if [ -r /proc/net/xt_qtaguid/stats ]; then
              head -n 180 /proc/net/xt_qtaguid/stats
            else
              echo "xt_qtaguid is not exposed on this kernel."
            fi
            echo "---- Android netd per-UID network accounting (best effort) ----"
            dumpsys netstats 2>/dev/null | grep -E 'uid=|uid |UID|iface=' | tail -n 220 || true
            echo "---- eBPF attribution capability (read-only) ----"
            [ -d /sys/fs/bpf ] && echo "BPF filesystem mounted" || echo "BPF filesystem unavailable"
            [ -r /sys/kernel/btf/vmlinux ] && echo "Kernel BTF available" || echo "Kernel BTF unavailable"
            [ -d /sys/fs/bpf/netd_shared ] && ls -la /sys/fs/bpf/netd_shared 2>/dev/null | head -n 80 || true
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
            echo "---- Timestamped packet event log (chronological bounded ring) ----"
            for FILE in "$EVENT_BASE.7" "$EVENT_BASE.6" "$EVENT_BASE.5" "$EVENT_BASE.4" "$EVENT_BASE.3" "$EVENT_BASE.2" "$EVENT_BASE.1" "$EVENT_BASE.0"; do
              [ -f "${'$'}FILE" ] || continue
              echo "### ${'$'}FILE"
              tail -n 100 "${'$'}FILE" 2>/dev/null || true
            done
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TSHARK=$(command -v tshark 2>/dev/null || true)
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TSHARK" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE · visible DNS metadata"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y dns -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e dns.qry.name -e dns.a -e dns.aaaa 2>/dev/null | head -n 180 || true
                echo "### ${'$'}FILE · visible TLS ClientHello metadata (not decrypted application data)"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y 'tls.handshake.type == 1' -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e tcp.srcport -e udp.srcport -e tcp.dstport -e udp.dstport -e tls.handshake.extensions_server_name -e tls.handshake.extensions_alpn_str -e tls.handshake.version 2>/dev/null | head -n 180 || true
              done
            elif [ -n "${'$'}TCPDUMP" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tshark/tcpdump are unavailable; only kernel header and socket metadata can be inspected."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
}EVENT_LOG_OK" -eq 1 ]; then
              echo "CAPTURE_MODE=EVENT_METADATA_ONLY (bounded timestamped packet metadata is active; full PCAP and kernel headers are unavailable)"
            fi
            echo "Oreshnik capture attached to the available IPv4/IPv6 INPUT, OUTPUT and FORWARD chains."
        """.trimIndent()

        private val STOP_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            for PIDFILE in "$PID_FILE" "$EVENT_PID_FILE" "$EVENT_LOGGER_PID_FILE"; do
              if [ -f "${'$'}PIDFILE" ]; then
                PID=$(cat "${'$'}PIDFILE" 2>/dev/null || true)
                case "${'$'}PID" in ''|*[!0-9]*) ;; *) kill "${'$'}PID" 2>/dev/null || true ;; esac
                rm -f "${'$'}PIDFILE"
              fi
            done
            rm -f "$EVENT_FIFO"
            for IPT in iptables ip6tables; do
              command -v "${'$'}IPT" >/dev/null 2>&1 || continue
              while "${'$'}IPT" -C OUTPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D OUTPUT -j $CHAIN; done
              while "${'$'}IPT" -C INPUT -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D INPUT -j $CHAIN; done
              while "${'$'}IPT" -C FORWARD -j $CHAIN 2>/dev/null; do "${'$'}IPT" -D FORWARD -j $CHAIN; done
              "${'$'}IPT" -F $CHAIN 2>/dev/null || true
              "${'$'}IPT" -X $CHAIN 2>/dev/null || true
            done
            echo "Oreshnik traffic capture stopped; bounded packet and event snapshots retained for review."
        """.trimIndent()

        private val READ_SCRIPT = """
            [ "$(id -u 2>/dev/null)" = "0" ] || { echo "ROOT_NOT_GRANTED: su did not grant UID 0." >&2; exit 77; }
            echo "---- Capture counters (IPv4 / IPv6 INPUT, OUTPUT, FORWARD) ----"
            iptables -nvxL $CHAIN 2>/dev/null || true
            ip6tables -nvxL $CHAIN 2>/dev/null || true

            echo "---- Package to UID inventory ----"
            cmd package list packages -U 2>/dev/null | sort | head -n 600
            echo "---- Live sockets/process ownership (best effort snapshot) ----"
            (ss -H -tunape 2>/dev/null | head -n 320) || (ss -tunap 2>/dev/null | head -n 320) || (netstat -tunap 2>/dev/null | head -n 320) || true
            echo "---- Legacy Android per-UID byte accounting (xt_qtaguid) ----"
            if [ -r /proc/net/xt_qtaguid/stats ]; then
              head -n 180 /proc/net/xt_qtaguid/stats
            else
              echo "xt_qtaguid is not exposed on this kernel."
            fi
            echo "---- Android netd per-UID network accounting (best effort) ----"
            dumpsys netstats 2>/dev/null | grep -E 'uid=|uid |UID|iface=' | tail -n 220 || true
            echo "---- eBPF attribution capability (read-only) ----"
            [ -d /sys/fs/bpf ] && echo "BPF filesystem mounted" || echo "BPF filesystem unavailable"
            [ -r /sys/kernel/btf/vmlinux ] && echo "Kernel BTF available" || echo "Kernel BTF unavailable"
            [ -d /sys/fs/bpf/netd_shared ] && ls -la /sys/fs/bpf/netd_shared 2>/dev/null | head -n 80 || true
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
            echo "---- Timestamped packet event log (chronological bounded ring) ----"
            for FILE in "$EVENT_BASE.7" "$EVENT_BASE.6" "$EVENT_BASE.5" "$EVENT_BASE.4" "$EVENT_BASE.3" "$EVENT_BASE.2" "$EVENT_BASE.1" "$EVENT_BASE.0"; do
              [ -f "${'$'}FILE" ] || continue
              echo "### ${'$'}FILE"
              tail -n 100 "${'$'}FILE" 2>/dev/null || true
            done
            echo "---- Decoded packet snapshot (chronological ring files) ----"
            TSHARK=$(command -v tshark 2>/dev/null || true)
            TCPDUMP=$(command -v tcpdump 2>/dev/null || true)
            if [ -n "${'$'}TSHARK" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE · visible DNS metadata"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y dns -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e dns.qry.name -e dns.a -e dns.aaaa 2>/dev/null | head -n 180 || true
                echo "### ${'$'}FILE · visible TLS ClientHello metadata (not decrypted application data)"
                "${'$'}TSHARK" -n -r "${'$'}FILE" -Y 'tls.handshake.type == 1' -T fields -E separator='|' -e frame.time -e ip.src -e ipv6.src -e ip.dst -e ipv6.dst -e tcp.srcport -e udp.srcport -e tcp.dstport -e udp.dstport -e tls.handshake.extensions_server_name -e tls.handshake.extensions_alpn_str -e tls.handshake.version 2>/dev/null | head -n 180 || true
              done
            elif [ -n "${'$'}TCPDUMP" ]; then
              # Read either an unsuffixed first savefile or numbered first file; tcpdump
              # versions differ in how the -C/-W rotating ring names its initial file.
              for FILE in "$CAPTURE_BASE" "${CAPTURE_BASE}0" "${CAPTURE_BASE}1" "${CAPTURE_BASE}2" "${CAPTURE_BASE}3" "${CAPTURE_BASE}4" "$CAPTURE_BASE.0" "$CAPTURE_BASE.1" "$CAPTURE_BASE.2" "$CAPTURE_BASE.3" "$CAPTURE_BASE.4"; do
                [ -f "${'$'}FILE" ] || continue
                echo "### ${'$'}FILE"
                "${'$'}TCPDUMP" -nn -tttt -vvv -A -r "${'$'}FILE" 2>/dev/null | tail -c 15000
              done
            else
              echo "tshark/tcpdump are unavailable; only kernel header and socket metadata can be inspected."
            fi
            echo "---- End of bounded traffic snapshot ----"
        """.trimIndent()
    }
}
