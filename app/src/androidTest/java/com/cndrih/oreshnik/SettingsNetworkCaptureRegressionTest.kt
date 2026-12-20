package com.cndrih.oreshnik

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cndrih.oreshnik.device.RootAccessManager
import com.cndrih.oreshnik.network.OreshnikProxySelector
import com.cndrih.oreshnik.network.PublicProxyRepository
import com.cndrih.oreshnik.network.TrafficCaptureLimits
import com.cndrih.oreshnik.network.TrafficCaptureManager
import com.cndrih.oreshnik.network.OreshnikVpnService
import com.google.android.material.switchmaterial.SwitchMaterial
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Proxy
import java.net.URI
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class SettingsNetworkCaptureRegressionTest {
    @Test
    fun settingsScreenExposesItsSectionsAndSafeControlsPersistChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val proxyPrefs = context.getSharedPreferences("public_proxy_settings", Context.MODE_PRIVATE)
        val proxySnapshot = HashMap(proxyPrefs.all)
        val categoryPrefs = context.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
        val categorySnapshot = HashMap(categoryPrefs.all)
        // Avoid a live public-proxy directory request in a UI-only settings inventory test.
        val proxyFixtureUrl = "socks5://127.0.0.1:1081"
        proxyPrefs.edit()
            .putString("servers_json", org.json.JSONArray().put(
                org.json.JSONObject().put("url", proxyFixtureUrl)
                    .put("protocol", "SOCKS5").put("country", "CI")
                    .put("latencyMs", -1).put("anonymity", "test")
                    .put("checkedAt", "").put("status", "listed-live")
            ).toString())
            .putLong("last_refresh", System.currentTimeMillis())
            .putString("selected_url", "")
            .putBoolean("enabled", false)
            .commit()

        try {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.settings() }
            var missing: List<String> = emptyList()
            scenario.onActivity { activity ->
                val visibleText = collectText(activity.window.decorView)
                listOf("Light", "Dark", "System").forEach { label ->
                    val tileLabel = findTextViewContaining(activity.window.decorView, label)
                        ?: error("Color mode option is missing: $label")
                    assertTrue("Color mode option is not selectable: $label",
                        clickableAncestor(tileLabel)?.isClickable == true)
                }
                val required = listOf(
                    "General", "Color mode",
                    "App", "Connectors", "Tools & runtime", "Tool permissions", "Turn all tools on",
                    "Device Use accessibility", "Browser Use", "Project workspace", "Ubuntu command environment",
                    "Chat attachments", "Maximum attachments per message", "Maximum file size",
                    "Performance", "Automatic RAM management", "Agent swarms", "Maximum concurrent subagents",
                    "Reasoning effort", "Image input (vision)", "Audio input", "AI interview & screen assistance",
                    "Add interview reference documents", "Floating interview assistant",
                    "Live microphone analysis", "Live screen observation & AI screenshots",
                    "Allow screen recording", "Floating-window permission", "Visible-screen access",
                    "Open floating interview assistant", "AI maintenance", "Advanced image verification",
                    "AI Garbage Cleaner", "Background AI processing", "Ubuntu Linux runtime",
                    "Runtime status", "Runtime diagnostics", "Ubuntu runtime logs",
                    "Proxy / VPN servers", "Routing method", "Selected server",
                    "Add custom proxy server", "Refresh public servers",
                    "Chat context", "Automatic context summary", "Agent execution safety", "Maximum agent steps",
                    "Tool approval policy", "Approval mode", "Tool categories",
                    "Memory & process debugging", "APK & reverse engineering", "Network & traffic diagnostics",
                    "Security assessment", "Storage & filesystem", "Developer runtimes", "Authorized target scope",
                    "Device & data", "Device root (SU)", "Notification permission", "Manage Android permissions",
                    "Accessibility permission", "Diagnostic logs (.txt)", "Database backup", "About", "About Oreshnik"
                )
                missing = required.filterNot { it in visibleText }
                if (visibleText.none { it.contains("There is no separate Android SDK Manager screen") }) {
                    missing = missing + "Ubuntu SDK/NDK installation guidance inside the persistent Ubuntu runtime"
                }
                if ("Start screen recording" !in visibleText && "Stop screen recording" !in visibleText) {
                    missing = missing + "Start or Stop screen recording"
                }
            }
            assertTrue("Settings inventory is missing: $missing", missing.isEmpty())

            scenario.onActivity { activity ->
                val originalRam = activity.prefs.autoResourceManagementEnabled
                val ramRow = findSettingsRow(activity.window.decorView, "Automatic RAM management")
                    ?: error("Automatic RAM management has no clickable settings row.")
                assertTrue("Automatic RAM management row is not clickable.", ramRow.isClickable)
                ramRow.performClick()
                assertEquals(!originalRam, activity.prefs.autoResourceManagementEnabled)

                val restoredRamRow = findSettingsRow(activity.window.decorView, "Automatic RAM management")
                    ?: error("Automatic RAM management row disappeared after update.")
                restoredRamRow.performClick()
                assertEquals(originalRam, activity.prefs.autoResourceManagementEnabled)

                val originalSummary = activity.prefs.autoSummarizeContextOnLimit
                val summaryRow = findSettingsRow(activity.window.decorView, "Automatic context summary")
                    ?: error("Automatic context summary has no clickable settings row.")
                summaryRow.performClick()
                assertEquals(!originalSummary, activity.prefs.autoSummarizeContextOnLimit)
                findSettingsRow(activity.window.decorView, "Automatic context summary")!!.performClick()
                assertEquals(originalSummary, activity.prefs.autoSummarizeContextOnLimit)

                val actionRows = listOf(
                    "Connectors",
                    "Tool permissions",
                    "Turn all tools on",
                    "Device Use accessibility",
                    "Browser Use",
                    "Project workspace",
                    "Ubuntu command environment",
                    "Maximum attachments per message",
                    "Maximum file size",
                    "Maximum concurrent subagents",
                    "Maximum agent steps",
                    "Approval mode",
                    "Add interview reference documents",
                    "Floating-window permission",
                    "Visible-screen access",
                    "Open floating interview assistant",
                    "AI Garbage Cleaner",
                    "Runtime status",
                    "Runtime diagnostics",
                    "Ubuntu runtime logs",
                    "Routing method",
                    "Selected server",
                    "Authorized target scope",
                    "Manage Android permissions",
                    "Accessibility permission",
                    "Diagnostic logs (.txt)",
                    "About Oreshnik"
                )
                actionRows.forEach { label ->
                    val row = findSettingsRow(activity.window.decorView, label)
                        ?: error("Settings action row is missing: $label")
                    assertTrue("Settings action row is not clickable: $label", row.isClickable)
                }
                assertTrue("Add custom proxy server button is missing or disabled.",
                    findTextViewContaining(activity.window.decorView, "Add custom proxy server")?.isEnabled == true)
                assertTrue("Refresh public servers button is missing or disabled.",
                    findTextViewContaining(activity.window.decorView, "Refresh public servers")?.isEnabled == true)
                val rootRow = findSettingsRow(activity.window.decorView, "Device root (SU)")
                    ?: error("Device root (SU) row is missing.")
                assertTrue("Device root (SU) switch is missing.", findSwitch(rootRow) != null)

                val switchRows = listOf(
                    Triple("Floating interview assistant",
                        activity.prefs.aiInterviewAssistantEnabled,
                        { enabled: Boolean -> activity.prefs.aiInterviewAssistantEnabled = enabled }),
                    Triple("Live microphone analysis",
                        activity.prefs.aiInterviewAudioEnabled,
                        { enabled: Boolean -> activity.prefs.aiInterviewAudioEnabled = enabled }),
                    Triple("Live screen observation & AI screenshots",
                        activity.prefs.aiScreenObservationEnabled,
                        { enabled: Boolean -> activity.prefs.aiScreenObservationEnabled = enabled }),
                    Triple("Allow screen recording",
                        activity.prefs.aiScreenRecordingEnabled,
                        { enabled: Boolean -> activity.prefs.aiScreenRecordingEnabled = enabled }),
                    Triple("Advanced image verification",
                        activity.prefs.advancedImageVerificationEnabled,
                        { enabled: Boolean -> activity.prefs.advancedImageVerificationEnabled = enabled })
                )
                switchRows.forEach { (label, original, _) ->
                    val row = findSettingsRow(activity.window.decorView, label)
                        ?: error("Settings switch row is missing: $label")
                    val toggle = findSwitch(row) ?: error("Settings switch control is missing: $label")
                    assertTrue("Settings switch is not enabled: $label", toggle.isEnabled)
                    toggle.performClick()
                    assertTrue("Settings toggle did not change: $label", findSwitch(row)?.isChecked != original)
                }
                // Restore the interview and image settings immediately; tests never leave capture enabled.
                switchRows.forEach { (label, original, setValue) ->
                    setValue(original)
                    val row = findSettingsRow(activity.window.decorView, label)
                        ?: error("Settings switch row disappeared during restoration: $label")
                    findSwitch(row)?.isChecked = original
                }

                val categories = activity.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
                val categoryRows = listOf(
                    "memory_debug" to "Memory & process debugging",
                    "apk_reverse" to "APK & reverse engineering",
                    "network" to "Network & traffic diagnostics",
                    "security_audit" to "Security assessment",
                    "storage" to "Storage & filesystem",
                    "developer" to "Developer runtimes"
                )
                categoryRows.forEach { (id, label) ->
                    val oldValue = categories.getBoolean(id, true)
                    val row = findSettingsRow(activity.window.decorView, label)
                        ?: error("$label category is missing.")
                    val toggle = findSwitch(row) ?: error("$label switch is missing.")
                    toggle.performClick()
                    assertEquals("$label did not update its setting.", !oldValue, categories.getBoolean(id, true))
                    toggle.performClick()
                    assertEquals("$label setting was not restored.", oldValue, categories.getBoolean(id, true))
                }
            }
        }
        } finally {
            restorePreferences(proxyPrefs, proxySnapshot)
            restorePreferences(categoryPrefs, categorySnapshot)
        }
    }

    @Test
    fun verifiedSocks5RoutingSelectionAndLocalBypassAreConsistent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("public_proxy_settings", Context.MODE_PRIVATE)
        val snapshot = HashMap(prefs.all)
        val vpnWasActive = OreshnikVpnService.isActive(context)
        try {
            val repository = PublicProxyRepository(context)
            val port = 10_000 + (System.nanoTime() % 49_000L).toInt()
            val endpoint = repository.addCustomEndpoint("socks5://127.0.0.1:$port")
            assertEquals("SOCKS5", endpoint.protocol)
            assertEquals("custom-not-tested", endpoint.status)
            assertEquals(endpoint.url, repository.selectedUrl())
            assertFalse("A newly added endpoint must not be enabled before verification.", repository.isEnabled())

            repository.setRoutingMode(PublicProxyRepository.ROUTE_FULL_DEVICE_VPN)
            assertEquals(PublicProxyRepository.ROUTE_FULL_DEVICE_VPN, repository.routingMode())
            repository.select(endpoint.url)
            assertFalse(repository.isEnabled())

            // This verifies the HTTP client routing policy, not a live VpnService tunnel.
            repository.setEnabled(true)
            OreshnikProxySelector.initialize(context)
            val remote = OreshnikProxySelector.select(URI("https://example.com"))
            assertEquals(1, remote.size)
            assertEquals(Proxy.Type.SOCKS, remote.single().type())

            val local = OreshnikProxySelector.select(URI("http://127.0.0.1:18765/health"))
            assertEquals("Loopback targets must bypass an upstream proxy.", Proxy.NO_PROXY, local.single())
            repository.setEnabled(false)
            assertFalse(repository.isEnabled())

            // Calling prepare is read-only. A null result means Android has already granted VPN consent;
            // a non-null intent means the OS will require its normal consent screen before connection.
            android.net.VpnService.prepare(context)
            assertEquals("A proxy configuration test must not change the live VPN state.", vpnWasActive, OreshnikVpnService.isActive(context))
        } finally {
            restorePreferences(prefs, snapshot)
        }
    }

    @Test
    fun trafficCaptureLimitsPersistAndRootlessStartIsRejectedSafely() = kotlinx.coroutines.runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = RootAccessManager(context)
        val manager = TrafficCaptureManager(context, root)
        val previousRootSetting = root.enabled
        val previousLimits = manager.captureLimits()
        try {
            val limits = TrafficCaptureLimits(
                pcapFileMiB = 2,
                pcapFileCount = 2,
                eventFileMiB = 1,
                eventFileCount = 3
            )
            manager.updateCaptureLimits(limits)
            assertEquals(limits, manager.captureLimits())
            assertEquals(7, manager.captureLimits().totalMiB)
            assertTrue(manager.captureLimitsSummary().contains("Combined ring limit: 7 MiB"))

            // Do not disturb a capture that was already running for the device owner.
            Assume.assumeFalse("A user traffic-capture session is already active.", manager.isEnabled())
            val rootReport = if (previousRootSetting) root.checkRoot() else ""
            val suConfirmed = previousRootSetting && Regex("\\buid=0(?:\\(|\\b)").containsMatchIn(rootReport)

            if (suConfirmed) {
                // Exercise the actual root capture path only when the user had already enabled SU
                // and Android's root manager confirms UID 0. Generate harmless loopback traffic.
                val started = manager.enable()
                assertTrue("Capture did not enter its active state: $started", manager.isEnabled())
                assertTrue(
                    "Root capture started without PCAP, packet-event or kernel-header capture support.",
                    manager.hasDeepCapture() || manager.hasEventLog() || manager.hasHeaderCapture()
                )
                try {
                    generateLoopbackTraffic()
                    val report = manager.read()
                    assertTrue("Traffic reader returned no capture report.", report.contains("Oreshnik traffic inspection"))
                    assertTrue(
                        "Capture report contains no evidence of the generated loopback packets.",
                        report.contains("127.0.0.1") || report.contains("ORESHNIK_CAPTURE")
                    )
                } finally {
                    if (manager.isEnabled()) manager.disable()
                }
                assertFalse("Traffic capture remained active after stop.", manager.isEnabled())
            } else {
                // Never request or assume Android SU during an automated test. The manager must refuse
                // before invoking tcpdump/iptables when the app's root toggle is disabled.
                root.enabled = false
                val failure = runCatching { manager.enable() }.exceptionOrNull()
                assertTrue("Rootless capture unexpectedly proceeded.", failure is IllegalArgumentException)
                assertTrue(failure?.message.orEmpty().contains("Enable Device Root (SU)"))
            }
        } finally {
            manager.updateCaptureLimits(previousLimits)
            root.enabled = previousRootSetting
        }
    }

    @Test
    fun vpnTunnelStartsAndStopsAfterAndroidConsentApproval() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Assume.assumeFalse("Do not replace an already-running Oreshnik VPN.", OreshnikVpnService.isActive(context))
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val anotherVpnActive = connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        Assume.assumeFalse("Another VPN is already active on this device.", anotherVpnActive)

        var stopped = false
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val consentIntent = VpnService.prepare(context)
            if (consentIntent != null) {
                scenario.onActivity { activity ->
                    activity.startActivityForResult(consentIntent, VPN_CONSENT_REQUEST_CODE)
                }
                assertTrue(
                    "The Android VPN confirmation was not approved. The test never bypasses Android's system consent.",
                    waitForVpnConsentApproval(context)
                )
            }
            assertNull("Android did not retain VPN consent after the system approval.", VpnService.prepare(context))

            val port = 10_000 + (System.nanoTime() % 49_000L).toInt()
            try {
                scenario.onActivity { activity ->
                    OreshnikVpnService.start(activity, "socks5://127.0.0.1:$port")
                }
                val deadline = SystemClock.elapsedRealtime() + 20_000L
                while (!OreshnikVpnService.isActive(context) && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(150L)
                }
                assertTrue("Oreshnik VPN service did not establish its Android tunnel.", OreshnikVpnService.isActive(context))
            } finally {
                scenario.onActivity { activity -> OreshnikVpnService.stop(activity) }
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                while (OreshnikVpnService.isActive(context) && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(150L)
                }
                stopped = !OreshnikVpnService.isActive(context)
            }
        }
        assertTrue("Oreshnik VPN service did not stop and release its tunnel.", stopped)

        // The app-level flag can flip while Android still keeps the tun0 default route
        // registered. A zombie VPN blackholes every other socket on the device (including
        // the CI adb transport), so require the framework network itself to disappear
        // before any later test starts.
        val frameworkDeadline = SystemClock.elapsedRealtime() + 15_000L
        var frameworkTunnelGone = false
        while (SystemClock.elapsedRealtime() < frameworkDeadline) {
            frameworkTunnelGone = connectivity.allNetworks.none { network ->
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
            if (frameworkTunnelGone) break
            SystemClock.sleep(200L)
        }
        assertTrue(
            "Android retained a VPN network after OreshnikVpnService stopped; the tun default route would blackhole device traffic.",
            frameworkTunnelGone
        )
    }

    /**
     * Approves only the positive action on Android's real VpnService confirmation screen.
     * This does not grant VPN permission through a shell/app-op or bypass system consent.
     */
    private fun waitForVpnConsentApproval(context: Context): Boolean {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val uiAutomation = instrumentation.uiAutomation
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (VpnService.prepare(context) == null) return true
            val root = runCatching { uiAutomation.rootInActiveWindow }.getOrNull()
            if (root != null) {
                runCatching { clickPositiveVpnConsentAction(root) }
            }
            SystemClock.sleep(200L)
        }
        return VpnService.prepare(context) == null
    }

    private fun clickPositiveVpnConsentAction(node: AccessibilityNodeInfo): Boolean {
        val acceptedLabels = setOf("ok", "allow", "start", "start now", "allow connection")
        val label = sequenceOf(node.text, node.contentDescription)
            .mapNotNull { it?.toString()?.trim()?.lowercase() }
            .firstOrNull { it in acceptedLabels }
        if (label != null && node.isEnabled) {
            var target: AccessibilityNodeInfo? = node
            while (target != null) {
                if (target.isClickable) {
                    return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                target = target.parent
            }
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (clickPositiveVpnConsentAction(child)) return true
        }
        return false
    }

    private companion object {
        const val VPN_CONSENT_REQUEST_CODE = 7601
    }

    private fun collectText(root: View): Set<String> {
        val values = linkedSetOf<String>()
        fun visit(view: View) {
            if (view is TextView) {
                val text = view.text?.toString()?.trim().orEmpty()
                if (text.isNotBlank()) values += text
                val hint = view.hint?.toString()?.trim().orEmpty()
                if (hint.isNotBlank()) values += hint
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return values
    }


    private fun clickableAncestor(view: View): View? {
        var current: View? = view
        while (current != null) {
            if (current.isClickable) return current
            current = current.parent as? View
        }
        return null
    }

    private fun findTextViewContaining(root: View, expected: String): TextView? {
        if (root is TextView && root.text?.toString()?.contains(expected) == true) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findTextViewContaining(root.getChildAt(index), expected)?.let { return it }
            }
        }
        return null
    }

    private fun findSettingsRow(root: View, title: String): View? {
        fun find(view: View): View? {
            if (view is ViewGroup) {
                if (view.tag == "row" && collectText(view).contains(title)) return view
                for (index in 0 until view.childCount) {
                    find(view.getChildAt(index))?.let { return it }
                }
            }
            return null
        }
        return find(root)
    }

    private fun findSwitch(root: View): SwitchMaterial? {
        if (root is SwitchMaterial) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findSwitch(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun generateLoopbackTraffic() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 8_000
        val accepted = AtomicBoolean(false)
        val worker = Thread {
            runCatching {
                server.accept().use { socket ->
                    accepted.set(true)
                    val buffer = ByteArray(64)
                    socket.getInputStream().read(buffer)
                    socket.getOutputStream().write("ORESHNIK_CAPTURE_LOOPBACK_OK".toByteArray())
                    socket.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", server.localPort), 5_000)
                socket.getOutputStream().write("ORESHNIK_CAPTURE_TEST".toByteArray())
                socket.getOutputStream().flush()
                val reply = ByteArray(64)
                val length = socket.getInputStream().read(reply)
                assertTrue("Loopback fixture did not return its response.", length > 0)
            }
            worker.join(9_000L)
            assertTrue("Loopback fixture did not accept the capture test connection.", accepted.get())
        } finally {
            server.close()
            worker.join(500L)
        }
    }

    private fun restorePreferences(
        preferences: android.content.SharedPreferences,
        snapshot: Map<String, *>
    ) {
        val editor = preferences.edit().clear()
        snapshot.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        check(editor.commit()) { "Could not restore proxy preferences after the regression test." }
    }
}
