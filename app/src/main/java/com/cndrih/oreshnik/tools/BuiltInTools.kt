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

    init {
        // Remove request-only files left behind if Android killed the process before a finally block ran.
        app.cacheDir.listFiles()?.filter {
            it.isFile && (it.name.startsWith("oreshnik-root-screen-") || it.name.startsWith("oreshnik-user-image-"))
        }?.forEach { runCatching { it.delete() } }
    }

    override val descriptor = ToolDescriptor(
        "device_use",
        "Android Device Use",
        "Launch an installed Android app by visible name or package (launch_app). After launch, inspect the foreground tree (read_tree) before acting. Use semantic selectors to click, long-press, scroll and enter text, or use screen-pixel gestures and screenshots when needed. Verify each state change; request user approval before final publishing, sending, purchasing or other irreversible actions. Accessibility is preferred; enabled SU is the fallback when Accessibility is unavailable.",
        "Use explicitly enabled Accessibility or Android SU permissions to inspect and control this device"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val action = request.arguments["action"]?.lowercase().orEmpty()
        val backend = request.arguments["backend"]?.lowercase().orEmpty().ifBlank { "auto" }
        val service = com.cndrih.oreshnik.device.DeviceUseAccessibilityService.current
        if (backend !in setOf("auto", "accessibility", "root")) {
            return ToolResult(false, "backend must be auto, accessibility or root.", "INVALID_BACKEND")
        }
        if (backend == "accessibility" && service == null) {
            return ToolResult(false, "Enable Oreshnik under Android Settings > Accessibility first. The requested Accessibility-only action was not routed through root.", "ACCESSIBILITY_DISABLED")
        }

        if (action in setOf("list_files", "read_file")) {
            if (!root.enabled) return ToolResult(false, "Shared-storage file access requires Device Root (SU) to be enabled.", "ROOT_REQUIRED")
            return runCatching {
                when (action) {
                    "list_files" -> {
                        val directory = safeUserFile(request.arguments["path"].orEmpty(), allowDirectory = true)
                        val listing = root.executeCancellable(
                            "test -d ${shellQuote(directory.absolutePath)} && ls -la ${shellQuote(directory.absolutePath)} | head -n 80"
                        )
                        ToolResult(true, "User-storage directory: ${directory.absolutePath}\n$listing")
                    }
                    else -> readUserFile(request.arguments["path"].orEmpty())
                }
            }.getOrElse { ToolResult(false, it.message ?: "User-storage file operation failed.", "DEVICE_FILE_ACCESS_FAILED") }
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
            return runCatching {
                val output = service.executeAction(request.arguments)
                val failed = output.startsWith("Unsupported") || output.startsWith("No active") ||
                    output.startsWith("No visible") || output.startsWith("No launchable") ||
                    output.contains("requires app_name") || output.contains("rejected") || output.contains("unavailable")
                ToolResult(!failed, output, if (failed) "ACCESSIBILITY_ACTION_FAILED" else null)
            }.getOrElse { ToolResult(false, it.message ?: "Accessibility action failed.", "ACCESSIBILITY_ACTION_FAILED") }
        }
        if (!root.enabled) {
            return ToolResult(false, "Enable Oreshnik in Android Settings > Accessibility, or enable Device Root (SU) in Oreshnik Settings. No device action was performed.", "DEVICE_USE_UNAVAILABLE")
        }

        return runCatching {
            when (action) {
                "launch_app" -> {
                    val requested = request.arguments["app_name"]?.trim().orEmpty()
                    require(requested.isNotBlank()) { "launch_app requires app_name." }
                    val target = app.packageManager.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
                        .mapNotNull { info ->
                            val label = runCatching { app.packageManager.getApplicationLabel(info).toString() }.getOrDefault("")
                            val launch = app.packageManager.getLaunchIntentForPackage(info.packageName)
                            if (launch != null && (label.equals(requested, true) ||
                                    info.packageName.equals(requested, true) ||
                                    info.packageName.endsWith(".$requested", true) ||
                                    label.contains(requested, true))) info.packageName to label else null
                        }
                        .sortedWith(compareBy<Pair<String, String>> {
                            if (it.second.equals(requested, true) || it.first.equals(requested, true)) 0 else 1
                        }.thenBy { it.first })
                        .firstOrNull() ?: error("No launchable installed app matched '$requested'.")
                    val launchOutput = root.executeCancellable("monkey -p ${shellQuote(target.first)} -c android.intent.category.LAUNCHER 1")
                    kotlinx.coroutines.delay(450L)
                    ToolResult(true, launchOutput + "\nLaunched ${target.second} (${target.first}).")
                }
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

    private fun safeUserFile(rawPath: String, allowDirectory: Boolean): java.io.File {
        require(rawPath.isNotBlank()) { "Provide a file path in Download, Documents, DCIM, Pictures, Movies or Music." }
        val candidate = java.io.File(rawPath).canonicalFile
        val storageRoot = android.os.Environment.getExternalStorageDirectory().canonicalFile
        val allowed = listOf("Download", "Documents", "DCIM", "Pictures", "Movies", "Music")
            .map { java.io.File(storageRoot, it).canonicalFile }
        require(allowed.any { rootDir ->
            candidate.path == rootDir.path || candidate.path.startsWith(rootDir.path + java.io.File.separator)
        }) { "Device file access is limited to shared Download, Documents, DCIM, Pictures, Movies and Music folders." }
        // The owning app process may not see shared-storage files under scoped storage.
        // Type and size validation are performed with SU in readUserFile instead.
        return candidate
    }

    private suspend fun readUserFile(rawPath: String): ToolResult {
        val file = safeUserFile(rawPath, allowDirectory = false)
        val size = root.executeCancellable(
            "test -f ${shellQuote(file.absolutePath)} && stat -c %s ${shellQuote(file.absolutePath)}"
        ).trim().toLongOrNull() ?: error("The selected path is not a readable regular file.")
        require(size in 1..(2L * 1024L * 1024L)) { "Files must be non-empty and no larger than 2 MiB." }
        val extension = file.extension.lowercase()
        if (extension in setOf("png", "jpg", "jpeg", "webp", "gif")) {
            val temporary = java.io.File(app.cacheDir, "oreshnik-user-image-${java.util.UUID.randomUUID()}.${extension}")
            try {
                root.executeCancellable("cp ${shellQuote(file.absolutePath)} ${shellQuote(temporary.absolutePath)} && chmod 644 ${shellQuote(temporary.absolutePath)}")
                val image = com.cndrih.oreshnik.data.AttachmentUtils.imageDataUrl(temporary.absolutePath, 1600)
                    ?: error("The selected image could not be decoded.")
                return ToolResult(true, "Temporary user image loaded for the selected vision model. The cache copy is removed immediately after encoding.", imageDataUrl = image)
            } finally {
                temporary.delete()
            }
        }
        require(extension in setOf("txt", "md", "csv", "tsv", "json", "xml", "html", "htm", "log", "ini", "conf", "yml", "yaml", "sql", "sh", "kt", "kts", "java", "py", "js", "ts", "css", "php")) {
            "Only small text files and common image formats can be read by Device Use."
        }
        val contents = root.executeCancellable("cat ${shellQuote(file.absolutePath)}")
        return ToolResult(true, "Contents of user file ${file.absolutePath} (capped by the root-output limit):\n$contents")
    }

    private suspend fun captureRootScreenshot(): String {
        require(root.enabled) { "Enable Device Root (SU) first." }
        val file = java.io.File(app.cacheDir, "oreshnik-live-screen-${java.util.UUID.randomUUID()}.png")
        try {
            root.executeCancellable("screencap -p ${shellQuote(file.absolutePath)} && chmod 644 ${shellQuote(file.absolutePath)}")
            require(file.isFile && file.length() > 0L && file.canRead()) { "Android screencap did not create a readable image." }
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
            val xml = root.executeCancellable(
                "uiautomator dump ${shellQuote(file.absolutePath)} >/dev/null 2>&1 && chmod 644 ${shellQuote(file.absolutePath)} && cat ${shellQuote(file.absolutePath)}; rm -f ${shellQuote(file.absolutePath)}"
            ).take(24000)
            require(xml.contains("<hierarchy")) { "uiautomator could not return the active window hierarchy." }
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
    override val descriptor = ToolDescriptor("browser_use", "Browser Use (in chat)", "Browse in the live browser panel embedded in this conversation: open, back, forward, reload, scroll, click, type, find, minimize, stop navigation or exit the browser. A blue glowing cursor marks automated pointer activity.", "Browse websites in the embedded chat browser")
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
        description = "Inspect the device's active or recent network traffic. Use action=apps to list package names and UIDs, then action=read to analyze outgoing/incoming/forwarded connections, DNS, TLS/SSL handshake metadata, destinations, ports, and plaintext HTTP methods/URLs/headers/body snippets when tcpdump is installed. HTTPS/TLS payloads, pinned apps and QUIC/HTTP3 application data remain encrypted; no pinning bypass. It cannot start or stop capture.",
        permissionLabel = "Read user-authorized packet metadata and available plaintext traffic after capture was explicitly started in Add to chat"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        return try {
            when (request.arguments["action"]?.lowercase().orEmpty().ifBlank { "read" }) {
                "status" -> ToolResult(true, buildString {
                    appendLine(if (manager.isEnabled()) "Traffic capture is active." else "Traffic capture is stopped.")
                    appendLine(if (manager.hasDeepCapture()) "Deep packet snapshot is available (tcpdump)." else "Header metadata only; no tcpdump snapshot is available.")
                    appendLine("Recent capture available: ${manager.hasRecentCapture()}.")
                })
                "apps" -> ToolResult(true, manager.listApps())
                "read" -> ToolResult(true, manager.read())
                else -> ToolResult(false, "Use action=status to check capture, apps to list package-to-UID mappings, or read to inspect the recent packet/socket evidence. PCAP remains interface-wide; correlate app UIDs with socket tuples and timestamps.", "TRAFFIC_CAPTURE_ACTION_NOT_ALLOWED")
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.error("TrafficCaptureTool", "Traffic inspection tool failed (${error.javaClass.simpleName}).", error)
            ToolResult(false, error.message ?: "Unable to read traffic capture.", "TRAFFIC_CAPTURE_READ_FAILED")
        }
    }
}
