package com.cndrih.oreshnik.tools

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import android.os.Build
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

class DeviceInfoTool(private val context: Context) : AgentTool {
    override val descriptor = ToolDescriptor(
        id = "device_info",
        name = "Device information",
        description = "Read basic Android device diagnostics such as manufacturer, model, Android version and app version.",
        permissionLabel = "Read basic device diagnostics"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val appVersion = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
        }.getOrDefault("unknown")
        val output = buildString {
            appendLine("Manufacturer: ${Build.MANUFACTURER}")
            appendLine("Model: ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            append("App version: $appVersion")
        }
        return ToolResult(true, output)
    }
}

class LocalTimeTool : AgentTool {
    override val descriptor = ToolDescriptor(
        id = "local_time",
        name = "Local time",
        description = "Read the current local date, time and timezone on this device.",
        permissionLabel = "Read local date and time"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val now = ZonedDateTime.now()
        val output = now.format(DateTimeFormatter.ofPattern("EEEE, yyyy-MM-dd HH:mm:ss z", Locale.getDefault()))
        return ToolResult(true, output)
    }
}


class DeviceUseTool(
    context: Context,
    private val root: com.cndrih.oreshnik.device.RootAccessManager
) : AgentTool {
    private val app = context.applicationContext
    override val descriptor = ToolDescriptor(
        "device_use",
        "Android Device Use",
        "Inspect the foreground accessibility tree, find visible controls by text/content description/view ID, click or long-press nodes, scroll, enter text, press Back, use screen-pixel gestures, or capture a live screenshot for the selected vision model. Uses the user-enabled Accessibility service first and optional enabled SU root fallback when requested or when Accessibility is unavailable.",
        "Use explicitly enabled Accessibility or Android SU permissions to inspect and control this device"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val action = request.arguments["action"]?.lowercase().orEmpty()
        val backend = request.arguments["backend"]?.lowercase().orEmpty().ifBlank { "auto" }
        val service = com.cndrih.oreshnik.device.DeviceUseAccessibilityService.current
        if (backend !in setOf("auto", "accessibility", "root")) {
            return ToolResult(false, "backend must be auto, accessibility or root.", "INVALID_BACKEND")
        }

        if (action == "screenshot") {
            val accessibilityImage = if (backend != "root" && service != null && android.os.Build.VERSION.SDK_INT >= 30) {
                runCatching { service.captureScreenshotDataUrl() }.getOrNull()
            } else null
            val image = accessibilityImage ?: if (root.enabled && backend != "accessibility") {
                captureRootScreenshot()
            } else if (backend == "accessibility" && service == null) {
                return ToolResult(false, "Enable Oreshnik under Android Settings > Accessibility first.", "ACCESSIBILITY_DISABLED")
            } else {
                return ToolResult(false, "Screenshot unavailable. Enable Accessibility or Device Root (SU); secure windows and some system surfaces may block capture.", "SCREENSHOT_UNAVAILABLE")
            }
            return ToolResult(true, "Live screenshot captured for this model request. It is encoded in memory only; no screenshot file is retained.", imageDataUrl = image)
        }

        if (backend != "root" && service != null) {
            return runCatching { ToolResult(true, service.executeAction(request.arguments)) }
                .getOrElse { ToolResult(false, it.message ?: "Accessibility action failed.", "ACCESSIBILITY_ACTION_FAILED") }
        }
        if (!root.enabled) {
            return ToolResult(false, "Enable Oreshnik in Android Settings > Accessibility, or enable Device Root (SU) in Oreshnik Settings. No device action was performed.", "DEVICE_USE_UNAVAILABLE")
        }

        return runCatching {
            when (action) {
                "read_tree", "find_node" -> ToolResult(true, readTreeViaRoot(request.arguments))
                "back" -> ToolResult(true, root.executeCancellable("input keyevent 4"))
                "tap" -> {
                    val x = integer(request.arguments, "x")
                    val y = integer(request.arguments, "y")
                    ToolResult(true, root.executeCancellable("input tap $x $y"))
                }
                "swipe" -> {
                    val x1 = integer(request.arguments, "x1")
                    val y1 = integer(request.arguments, "y1")
                    val x2 = integer(request.arguments, "x2")
                    val y2 = integer(request.arguments, "y2")
                    val duration = (request.arguments["duration_ms"]?.toLongOrNull() ?: 450L).coerceIn(80L, 1800L)
                    ToolResult(true, root.executeCancellable("input swipe $x1 $y1 $x2 $y2 $duration"))
                }
                "type_text" -> {
                    val text = request.arguments["text"].orEmpty().take(2000)
                    require(text.isNotEmpty()) { "Text is empty." }
                    ToolResult(true, root.executeCancellable("input text ${shellQuote(text.replace(" ", "%s"))}"))
                }
                "scroll" -> {
                    val metrics = app.resources.displayMetrics
                    val centerX = metrics.widthPixels / 2
                    val startY = if (request.arguments["direction"] == "up") metrics.heightPixels * 3 / 4 else metrics.heightPixels / 4
                    val endY = if (request.arguments["direction"] == "up") metrics.heightPixels / 4 else metrics.heightPixels * 3 / 4
                    ToolResult(true, root.executeCancellable("input swipe $centerX $startY $centerX $endY 420"))
                }
                else -> ToolResult(false, "Root backend supports screenshot, read_tree, find_node, tap, swipe, scroll, Back and text entry. Use Accessibility for selector-based click and long-click.", "ROOT_ACTION_UNSUPPORTED")
            }
        }.getOrElse { ToolResult(false, it.message ?: "Root Device Use failed.", "ROOT_DEVICE_USE_FAILED") }
    }

    private suspend fun captureRootScreenshot(): String {
        require(root.enabled) { "Enable Device Root (SU) first." }
        val file = java.io.File(app.cacheDir, "oreshnik-live-screen-${java.util.UUID.randomUUID()}.png")
        try {
            root.executeCancellable("screencap -p ${shellQuote(file.absolutePath)}")
            require(file.isFile && file.length() > 0L) { "Android screencap did not create an image." }
            return com.cndrih.oreshnik.data.AttachmentUtils.imageDataUrl(file.absolutePath, 1600)
                ?: error("Could not encode the root screenshot.")
        } finally {
            // Root fallback uses a short-lived cache file; delete it even on failures/cancellation.
            file.delete()
        }
    }

    private suspend fun readTreeViaRoot(args: Map<String, String>): String {
        require(root.enabled)
        val file = java.io.File(app.cacheDir, "oreshnik-uiautomator-${java.util.UUID.randomUUID()}.xml")
        try {
            root.executeCancellable("uiautomator dump ${shellQuote(file.absolutePath)} >/dev/null 2>&1 && cat ${shellQuote(file.absolutePath)}")
            require(file.isFile) { "uiautomator could not read the active window hierarchy." }
            val xml = file.readText().take(24000)
            val selector = args["selector"].orEmpty()
            if (args["action"] == "find_node" && selector.isNotBlank()) {
                return xml.lineSequence().firstOrNull { it.contains(selector, true) }?.let(::redactUiTree)
                    ?: "No node matched selector: $selector"
            }
            return "Root uiautomator hierarchy (limited to 24,000 characters):\n" + redactUiTree(xml)
        } finally {
            file.delete()
        }
    }

    private fun redactUiTree(xml: String): String =
        xml.replace(Regex("""(?is)<node(?=[^>]*(?:password="true"|content-desc="[^"]*(?:password|otp|passcode)))[^>]*/>"""), "[REDACTED_SENSITIVE_NODE]")
            .take(24000)

    private fun integer(args: Map<String, String>, name: String): Int =
        args[name]?.toFloatOrNull()?.toInt()?.coerceIn(0, 20000) ?: error("$name must be a screen-pixel coordinate.")

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

class BrowserUseTool : AgentTool {
    override val descriptor = ToolDescriptor("browser_use", "Browser Use (in chat)", "Browse in the live browser panel embedded in this conversation: open, back, forward, reload, scroll, click, type and find.", "Browse websites in the embedded chat browser")
    override suspend fun execute(request: ToolRequest) = ToolResult(false, "Browser actions are handled by the in-chat browser panel.")
}


class RootShellTool(private val manager: com.cndrih.oreshnik.device.RootAccessManager) : AgentTool {
    override val descriptor = ToolDescriptor(
        id = "root_shell",
        name = "Device Root (SU)",
        description = "Run a shell command as Android root using su. Root must be enabled in settings and the user must approve every exact command.",
        permissionLabel = "Run an explicitly approved Android root command"
    )
    override suspend fun execute(request: ToolRequest): ToolResult {
        val command = request.arguments["command"].orEmpty()
        if (command.isBlank()) return ToolResult(false, "A command is required.")
        return try {
            ToolResult(true, manager.executeCancellable(command))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.error("RootShell", "Approved root command failed", error)
            ToolResult(false, error.message ?: "Root command failed", "ROOT_EXECUTION_FAILED")
        }
    }
}

class TrafficCaptureTool(
    private val manager: com.cndrih.oreshnik.network.TrafficCaptureManager
) : AgentTool {
    override val descriptor = ToolDescriptor(
        id = "traffic_capture",
        name = "Traffic capture reader",
        description = "Read recent, explicitly enabled Oreshnik iptables/VPN packet-header diagnostics and counters. Metadata only: IP addresses, ports, protocol and TCP flags. It cannot start or stop capture; the user controls capture in Settings.",
        permissionLabel = "Read traffic-capture metadata after the user enabled capture in Settings"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        return when (request.arguments["action"]?.lowercase().orEmpty().ifBlank { "read" }) {
            "status" -> ToolResult(true, if (manager.isEnabled()) "Traffic capture is enabled." else "Traffic capture is disabled.")
            "read" -> runCatching { ToolResult(true, manager.read()) }
                .getOrElse { ToolResult(false, it.message ?: "Unable to read traffic capture.", "TRAFFIC_CAPTURE_READ_FAILED") }
            else -> ToolResult(false, "Use action=read or action=status. Capture can only be enabled or disabled in Settings.", "TRAFFIC_CAPTURE_ACTION_NOT_ALLOWED")
        }
    }
}
