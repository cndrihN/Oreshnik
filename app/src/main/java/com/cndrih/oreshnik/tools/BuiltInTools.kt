package com.cndrih.oreshnik.tools

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.provider.CalendarContract
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.data.RichResult
import android.content.Intent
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

/**
 * Reads an approximate, one-shot location only after the Connectors screen has granted
 * access and the per-device Location policy permits the request. No location is persisted.
 */
class DeviceLocationTool(context: Context) : AgentTool {
    private val app = context.applicationContext

    override val descriptor = ToolDescriptor(
        id = "location_context",
        name = "Device location",
        description = "Read the device's approximate current latitude, longitude, accuracy and sample time. Uses Android location permission and the Location consent setting. Does not track continuously or reverse-geocode the result.",
        permissionLabel = "Read approximate device location using Android location permission"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val coarse = app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val fine = app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!coarse && !fine) {
            return ToolResult(false, "Location permission is not granted. Open Settings > Connectors > Location and choose Ask each time or Always, then grant Android's approximate-location permission.", "LOCATION_PERMISSION_REQUIRED")
        }

        return try {
            val manager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                .filter { provider -> runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false) }
            if (providers.isEmpty()) {
                return ToolResult(false, "Android has no enabled location provider. Enable Location services and try again.", "LOCATION_PROVIDER_DISABLED")
            }

            val lastKnown = providers.mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }.maxByOrNull { it.time }
            val ageMs = lastKnown?.let { (System.currentTimeMillis() - it.time).coerceAtLeast(0L) }
            val location = if (lastKnown != null && ageMs != null && ageMs <= MAX_ACCEPTABLE_CACHE_AGE_MS) {
                lastKnown
            } else {
                val provider = providers.firstOrNull { it == LocationManager.NETWORK_PROVIDER } ?: providers.first()
                withTimeoutOrNull(LOCATION_TIMEOUT_MS) { awaitSingleUpdate(manager, provider) } ?: lastKnown
            } ?: return ToolResult(false, "Android did not return a location. Check device location services and try again.", "LOCATION_UNAVAILABLE")

            val sampledAt = java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.MEDIUM, java.text.DateFormat.MEDIUM, Locale.getDefault()
            ).format(java.util.Date(location.time))
            val accuracy = if (location.hasAccuracy()) String.format(Locale.getDefault(), "%.0f m", location.accuracy) else "not reported"
            val freshness = ((System.currentTimeMillis() - location.time).coerceAtLeast(0L) / 1000L)
            ToolResult(true, buildString {
                appendLine("Approximate device location (not continuously tracked):")
                appendLine("Latitude: ${location.latitude}")
                appendLine("Longitude: ${location.longitude}")
                appendLine("Accuracy: $accuracy")
                appendLine("Sampled: $sampledAt")
                append("Sample age: $freshness seconds")
            })
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: SecurityException) {
            ToolResult(false, "Android denied location access. Re-open Settings > Connectors > Location and grant approximate location permission.", "LOCATION_PERMISSION_DENIED")
        } catch (error: Exception) {
            AppFileLogger.error("DeviceLocationTool", "One-shot location read failed.", error)
            ToolResult(false, error.message ?: "Unable to read device location.", "LOCATION_READ_FAILED")
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun awaitSingleUpdate(manager: LocationManager, provider: String): Location? =
        suspendCancellableCoroutine { continuation ->
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    runCatching { manager.removeUpdates(this) }
                    if (continuation.isActive) continuation.resume(location)
                }
                override fun onProviderEnabled(provider: String) = Unit
                override fun onProviderDisabled(provider: String) = Unit
                @Deprecated("Deprecated by Android; retained for legacy location providers.")\n                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            }
            continuation.invokeOnCancellation { runCatching { manager.removeUpdates(listener) } }
            try {
                manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }

    private companion object {
        const val LOCATION_TIMEOUT_MS = 12_000L
        const val MAX_ACCEPTABLE_CACHE_AGE_MS = 5 * 60 * 1000L
    }
}

/**
 * Reads only event title/time/location over a bounded future window. It never writes,
 * modifies or deletes calendar data, and intentionally omits descriptions and attendees.
 */
class CalendarReadTool(context: Context) : AgentTool {
    private val app = context.applicationContext

    override val descriptor = ToolDescriptor(
        id = "calendar_read",
        name = "Calendar reader",
        description = "Read upcoming calendar event titles, start/end times and optional event locations for the current AI request. Read-only. The Calendar consent setting and Android READ_CALENDAR permission must both allow access.",
        permissionLabel = "Read calendar event titles, times and locations"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        if (app.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return ToolResult(false, "Calendar permission is not granted. Open Settings > Connectors > Calendar, choose Ask each time or Always, and grant Android's calendar-read permission.", "CALENDAR_PERMISSION_REQUIRED")
        }

        val daysAhead = request.arguments["days_ahead"]?.toIntOrNull()?.coerceIn(1, MAX_DAYS_AHEAD) ?: 7
        val maxEvents = request.arguments["max_events"]?.toIntOrNull()?.coerceIn(1, MAX_EVENTS) ?: 25
        val begin = System.currentTimeMillis()
        val end = begin + daysAhead.toLong() * 24L * 60L * 60L * 1000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also { builder ->
            android.content.ContentUris.appendId(builder, begin)
            android.content.ContentUris.appendId(builder, end)
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION
        )

        return try {
            val rows = mutableListOf<String>()
            app.contentResolver.query(
                uri, projection, null, null,
                CalendarContract.Instances.BEGIN + " ASC"
            )?.use { cursor ->
                val titleColumn = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
                val beginColumn = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
                val endColumn = cursor.getColumnIndex(CalendarContract.Instances.END)
                val allDayColumn = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                val locationColumn = cursor.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                while (cursor.moveToNext() && rows.size < maxEvents) {
                    val title = if (titleColumn >= 0) cursor.getString(titleColumn).orEmpty() else ""
                    val startsAt = if (beginColumn >= 0) cursor.getLong(beginColumn) else 0L
                    val endsAt = if (endColumn >= 0) cursor.getLong(endColumn) else startsAt
                    val allDay = allDayColumn >= 0 && cursor.getInt(allDayColumn) != 0
                    val location = if (locationColumn >= 0) cursor.getString(locationColumn)?.trim().orEmpty() else ""
                    val startText = formatEventTime(startsAt, allDay)
                    val endText = if (allDay) "" else " – " + formatEventTime(endsAt, false)
                    val safeTitle = title.replace(Regex("[\\r\\n\\u0000-\\u001F]"), " ").take(180).ifBlank { "(Untitled event)" }
                    rows += buildString {
                        append(safeTitle)
                        append(" · ")
                        append(startText)
                        append(endText)
                        if (location.isNotBlank()) append(" · ").append(location.replace(Regex("[\\r\\n\\u0000-\\u001F]"), " ").take(180))
                    }
                }
            }
            val output = if (rows.isEmpty()) {
                "No calendar events were found in the next $daysAhead days."
            } else {
                "Upcoming calendar events (read-only; next $daysAhead days):\n" + rows.mapIndexed { index, row -> "${index + 1}. $row" }.joinToString("\n")
            }
            ToolResult(true, output.take(MAX_OUTPUT_CHARS))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: SecurityException) {
            ToolResult(false, "Android denied calendar access. Re-open Settings > Connectors > Calendar and grant calendar-read permission.", "CALENDAR_PERMISSION_DENIED")
        } catch (error: Exception) {
            AppFileLogger.error("CalendarReadTool", "Calendar query failed.", error)
            ToolResult(false, error.message ?: "Unable to read calendar events.", "CALENDAR_READ_FAILED")
        }
    }

    private fun formatEventTime(epochMs: Long, allDay: Boolean): String {
        val pattern = if (allDay) "EEE, yyyy-MM-dd" else "EEE, yyyy-MM-dd HH:mm"
        return java.text.SimpleDateFormat(pattern, Locale.getDefault()).format(java.util.Date(epochMs))
    }

    private companion object {
        const val MAX_DAYS_AHEAD = 30
        const val MAX_EVENTS = 50
        const val MAX_OUTPUT_CHARS = 12_000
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
        "List launchable installed apps with their real app icons (list_apps), or launch an app by visible name or package (launch_app). For app launching, return Home and visibly navigate/tap the launcher icon with the arrow pointer when the launcher exposes it; otherwise use the direct Android launch intent as a fallback and report that. Gestures and selector clicks show a visible arrow pointer. After launch, inspect the foreground tree (read_tree) before acting. Use semantic selectors to click, long-press, scroll and enter text, or use screen-pixel gestures and screenshots when needed. Device screenshots require the Live screen observation & AI screenshots setting. User-approved screen recording is available through start_screen_recording, screen_recording_status and stop_screen_recording; start_screen_recording opens Oreshnik and requests Android's explicit MediaProjection approval before recording begins. Recording is disabled unless the corresponding Settings switch is on. Device file listing/reading is limited to shared Download, Documents, DCIM, Pictures, Movies and Music folders; Android/data and Android/obb are protected and must not be probed. For other files ask the user to attach them through Android's system file picker and use the current chat attachment. Verify each state change; request user approval before final publishing, sending, purchasing or other irreversible actions. Accessibility is preferred; enabled SU is the fallback when Accessibility is unavailable.",
        "Use explicitly enabled Accessibility or Android SU permissions to inspect and control this device"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val action = request.arguments["action"]?.lowercase().orEmpty()
        val backend = request.arguments["backend"]?.lowercase().orEmpty().ifBlank { "auto" }
        val service = com.cndrih.oreshnik.device.DeviceUseAccessibilityService.current
        if (backend !in setOf("auto", "accessibility", "root")) {
            return ToolResult(false, "backend must be auto, accessibility or root.", "INVALID_BACKEND")
        }
        if (action == "list_apps") {
            return try {
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val installed = app.packageManager.queryIntentActivities(launcher, 0)
                    .mapNotNull { resolve ->
                        val info = resolve.activityInfo?.applicationInfo ?: return@mapNotNull null
                        val packageName = info.packageName
                        if (packageName.isBlank()) return@mapNotNull null
                        val label = runCatching { resolve.loadLabel(app.packageManager).toString() }
                            .getOrDefault(packageName)
                        val version = runCatching {
                            @Suppress("DEPRECATION")
                            app.packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
                        }.getOrDefault("")
                        RichResult.installedApp(
                            packageName,
                            label,
                            listOf(packageName, version.takeIf { it.isNotBlank() }?.let { "v$it" })
                                .filterNotNull().joinToString(" · ")
                        )
                    }
                    .distinctBy { it.packageName }
                    .sortedBy { it.title.lowercase(Locale.ROOT) }
                    .take(60)
                ToolResult(
                    true,
                    "Launchable installed applications: ${installed.size}. Select an app card to open it.",
                    richResults = installed
                )
            } catch (error: Exception) {
                ToolResult(false, error.message ?: "Unable to list installed applications.", "APP_LIST_FAILED")
            }
        }
        if (action == "screen_recording_status") {
            val recording = com.cndrih.oreshnik.interview.ScreenRecordingService.isRecording
            val last = com.cndrih.oreshnik.interview.ScreenRecordingService.lastRecording(app)
            return ToolResult(
                true,
                if (recording) "Screen recording is active. Use stop_screen_recording to finish and save the MP4."
                else "Screen recording is not active." +
                    (last?.let { " Last saved recording: ${it.name} · ${it.length() / (1024 * 1024)} MB" } ?: "")
            )
        }
        if (action == "stop_screen_recording") {
            if (!com.cndrih.oreshnik.interview.ScreenRecordingService.isRecording) {
                return ToolResult(true, "No screen recording is active.")
            }
            com.cndrih.oreshnik.interview.ScreenRecordingService.stop(app)
            AppFileLogger.functionEvent("ScreenRecording", "toolStop", "REQUESTED")
            return ToolResult(true, "Screen recording stop requested. Android is finalizing the MP4 in Oreshnik's app-specific Movies folder.")
        }
        if (action == "start_screen_recording") {
            val enabled = app.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
                .getBoolean("ai_screen_recording_enabled", false)
            if (!enabled) {
                return ToolResult(
                    false,
                    "Screen recording is disabled. Enable Allow screen recording in Oreshnik Settings first.",
                    "SCREEN_RECORDING_DISABLED"
                )
            }
            if (com.cndrih.oreshnik.interview.ScreenRecordingService.isRecording) {
                return ToolResult(true, "Screen recording is already active.")
            }
            return runCatching {
                val intent = Intent(app, com.cndrih.oreshnik.MainActivity::class.java).apply {
                    this.action = "com.cndrih.oreshnik.ACTION_REQUEST_SCREEN_RECORDING"
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                app.startActivity(intent)
                AppFileLogger.functionEvent("ScreenRecording", "toolStart", "CONSENT_REQUESTED")
                ToolResult(
                    true,
                    "Oreshnik opened the Android screen-capture approval prompt. Recording begins only after the user accepts that system dialog."
                )
            }.getOrElse { error ->
                AppFileLogger.warn("ScreenRecording", "AI tool could not open the Android consent flow (${error.javaClass.simpleName}).")
                ToolResult(
                    false,
                    "Unable to open the screen recording consent flow. Open Oreshnik Settings and start screen recording manually: " +
                        (error.message ?: error.javaClass.simpleName),
                    "SCREEN_RECORDING_CONSENT_UNAVAILABLE"
                )
            }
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
            }.getOrElse { error ->
                val message = error.message ?: "User-storage file operation failed."
                val pathRejected = message.startsWith("Device file access is limited") ||
                    message.startsWith("Provide a file path in Download")
                ToolResult(
                    false,
                    if (pathRejected) {
                        message + " Android/data and Android/obb are protected; do not retry those paths. Ask the user to attach the file using Android's system file picker, or select a supported shared folder."
                    } else message,
                    if (pathRejected) "PATH_NOT_ALLOWED" else "DEVICE_FILE_ACCESS_FAILED"
                )
            }
        }

        if (action == "screenshot") {
            val screenObservationEnabled = app.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
                .getBoolean("ai_screen_observation_enabled", false)
            if (!screenObservationEnabled) {
                return ToolResult(
                    false,
                    "AI screenshots are disabled. Enable Live screen observation & AI screenshots in Oreshnik Settings first.",
                    "SCREEN_OBSERVATION_DISABLED"
                )
            }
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
            val result = runCatching {
                val output = service.executeAction(request.arguments)
                val succeeded = DeviceUseResultPolicy.isSuccessful(action, output)
                ToolResult(
                    succeeded,
                    output,
                    if (succeeded) null else "ACCESSIBILITY_ACTION_FAILED"
                )
            }.getOrElse { ToolResult(false, it.message ?: "Accessibility action failed.", "ACCESSIBILITY_ACTION_FAILED") }
            return addPostActionScreenshot(result, backend, service)
        }
        if (!root.enabled) {
            return ToolResult(false, "Enable Oreshnik in Android Settings > Accessibility, or enable Device Root (SU) in Oreshnik Settings. No device action was performed.", "DEVICE_USE_UNAVAILABLE")
        }

        val rootResult = runCatching {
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
                    // ACTION_SCROLL_FORWARD ("down") maps to a finger swipe up. Keep the
                    // same convention as the Accessibility backend, including its default.
                    val fingerMovesDown = RootDeviceUseResultPolicy.fingerMovesDown(request.arguments["direction"])
                    val startY = if (fingerMovesDown) metrics.heightPixels / 4 else metrics.heightPixels * 3 / 4
                    val endY = if (fingerMovesDown) metrics.heightPixels * 3 / 4 else metrics.heightPixels / 4
                    ToolResult(true, root.executeCancellable("input swipe $centerX $startY $centerX $endY 420"))
                }
                else -> ToolResult(false, "Root backend supports screenshot, read_tree, find_node, tap, swipe, scroll, Back and text entry. Use Accessibility for selector-based click and long-click.", "ROOT_ACTION_UNSUPPORTED")
            }
        }.getOrElse { ToolResult(false, it.message ?: "Root Device Use failed.", "ROOT_DEVICE_USE_FAILED") }
        val validatedRootResult = if (
            rootResult.success && !RootDeviceUseResultPolicy.isSuccessful(action, rootResult.output)
        ) {
            ToolResult(
                false,
                rootResult.output,
                "ROOT_DEVICE_ACTION_FAILED"
            )
        } else rootResult
        return addPostActionScreenshot(validatedRootResult, backend, service)
    }

    /**
     * When the user explicitly enables screen observation, automatically attach an ephemeral
     * screenshot after Device Use actions so the model can verify the resulting visible state.
     * The screenshot is never retained in conversation history or written to shared storage.
     */
    private suspend fun addPostActionScreenshot(
        result: ToolResult,
        backend: String,
        service: com.cndrih.oreshnik.device.DeviceUseAccessibilityService?
    ): ToolResult {
        if (!result.success || result.imageDataUrl != null) return result
        val enabled = app.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
            .getBoolean("ai_screen_observation_enabled", false)
        if (!enabled) return result
        val image = if (backend != "root" && service != null && Build.VERSION.SDK_INT >= 30) {
            runCatching { service.captureScreenshotDataUrl(1400) }.getOrNull()
        } else if (root.enabled && backend != "accessibility") {
            runCatching { captureRootScreenshot() }.getOrNull()
        } else null
        return if (image.isNullOrBlank()) {
            AppFileLogger.info("DeviceUse", "Post-action screenshot skipped: unavailable or blocked by Android.")
            result
        } else {
            AppFileLogger.functionEvent(
                "DeviceUse", "postActionScreenshot", "ATTACHED",
                "backend=$backend actionOutputChars=${result.output.length}"
            )
            result.copy(
                output = result.output + "\nVisible-screen snapshot attached for verification.",
                imageDataUrl = image
            )
        }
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
            // Keep uiautomator's stderr/stdout: the XML dumper reports device/window failures there.
            // Do not truncate the one-line XML until after selector matching is complete.
            val command = buildString {
                append("dump_output=\$(uiautomator dump ${shellQuote(file.absolutePath)} 2>&1); ")
                append("dump_status=\$?; ")
                append("printf '%s\\n' \"\$dump_output\"; ")
                append("if [ -s ${shellQuote(file.absolutePath)} ]; then ")
                append("chmod 644 ${shellQuote(file.absolutePath)} && cat ${shellQuote(file.absolutePath)}; ")
                append("else printf '%s\\n' 'uiautomator did not create a hierarchy XML file.'; fi; ")
                append("rm -f ${shellQuote(file.absolutePath)}; ")
                append("printf 'uiautomator_exit_code=%s\\n' \"\$dump_status\"")
            }
            val output = root.executeCancellable(command, maxOutputChars = 2 * 1024 * 1024)
            if (output.contains("[ROOT OUTPUT TRUNCATED]")) {
                throw IllegalStateException(
                    "The Android UI hierarchy exceeded the 2 MiB safety capture limit. Narrow the foreground screen or inspect a smaller window before retrying."
                )
            }
            val xmlStart = output.indexOf("<hierarchy")
            if (xmlStart < 0) {
                throw IllegalStateException(
                    "uiautomator could not read the active window hierarchy. Unlock the device and bring the target app to the foreground, then retry. Diagnostic output: " +
                        output.replace(Regex("\\s+"), " ").take(1400)
                )
            }
            val xml = output.substring(xmlStart)
            val selector = args["selector"].orEmpty()
            if (args["action"] == "find_node") {
                require(selector.isNotBlank()) { "find_node requires selector text, content description or resource ID." }
                val node = RootUiHierarchyParser.findNode(xml, selector)
                    ?: throw IllegalStateException("No node matched selector: $selector. The hierarchy was inspected in full; try visible text, content description or resource ID.")
                return "Matching UI node:\n$node"
            }
            return RootUiHierarchyParser.summarize(xml, 24000)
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
    override val descriptor = ToolDescriptor(
        "browser_use",
        "Browser Use (in chat)",
        "Operate the embedded website browser: for action=search, provide non-empty query text (preferred) or search_query/q/text/value/exact_phrase; use engine=google, bing or duckduckgo. Navigate pages and article links, inspect DOM/forms and JavaScript/network errors, scroll nested page containers, capture viewport screenshots, download page contents or linked files to Android Downloads, and check download status. For file inputs, tap the visible upload control; the native chooser offers files attached to the active conversation or Browse device storage via Android's system picker. Only user-selected content URIs are shared with the website; never scan arbitrary storage or claim an upload until the site confirms it. Fill safe public form fields, focus inputs for manual typing, and use user-confirmed one-time sign-in autofill and form submission. Never read passwords, OTPs, tokens, cookies or payment fields.",
        "Browse and inspect websites in the embedded chat browser"
    )
    override suspend fun execute(request: ToolRequest) = ToolResult(false, "Browser actions are handled by the in-chat browser panel.")
}


class RootShellTool(private val manager: com.cndrih.oreshnik.device.RootAccessManager) : AgentTool {
    override val descriptor = ToolDescriptor(
        id = "root_shell",
        name = "Device Root (SU)",
        description = "Run one non-interactive shell command as Android root using su. Root must be enabled in Settings and the user must approve the exact command. Standard input is closed after launch, so interactive prompts are not supported. Commands default to a 60-second timeout; set timeout_seconds from 1 to 300 for a known longer operation. Do not run foreground daemons or endless commands; start an approved service in the background with output redirected and return its PID.",
        permissionLabel = "Run an explicitly approved Android root command"
    )
    override suspend fun execute(request: ToolRequest): ToolResult {
        val command = request.arguments["command"].orEmpty().trim()
        if (command.isBlank()) return ToolResult(false, "A command is required.")
        val timeoutSeconds = request.arguments["timeout_seconds"]?.toLongOrNull() ?: 60L
        if (timeoutSeconds !in 1L..300L) {
            return ToolResult(false, "timeout_seconds must be an integer from 1 to 300.", "INVALID_TIMEOUT")
        }
        return try {
            ToolResult(true, manager.executeCancellable(
                command,
                timeoutMs = timeoutSeconds * 1000L,
                sensitiveOutput = true
            ))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Root command text and output can contain private paths or secrets; keep them out of logs.
            AppFileLogger.warn("RootShell", "Approved root command failed (${error.javaClass.simpleName}); command and output omitted from diagnostics.")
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
        description = "Inspect user-authorized live/recent network capture. action=status reports root-gated capture state and configured bounds; action=capabilities probes granted SU, kernel, iptables/nftables, tcpdump/tshark, BPF/BTF and UID-accounting support; action=storage reports actual ring files and free disk space; action=apps lists package-to-UID, per-UID accounting and socket owners; action=read/events returns bounded packet metadata, DNS/TLS handshake details, endpoints, ports, socket UID/inode/process snapshots, conntrack and local PCAP decoding. PCAP and event logs are separate configurable, hard-bounded rotating rings. Per-app attribution combines kernel packet UID fields, extended sockets, package UIDs and Android accounting where available; it is never guaranteed when the OEM kernel hides those sources. HTTPS/TLS payloads remain encrypted; no CA is installed, no TLS interception or certificate-pinning bypass is performed. It cannot start/stop capture or modify root settings.",
        permissionLabel = "Read user-authorized packet metadata and available plaintext traffic after capture was explicitly started in Add to chat"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        return try {
            when (request.arguments["action"]?.lowercase().orEmpty().ifBlank { "read" }) {
                "status" -> ToolResult(true, buildString {
                    appendLine(if (manager.isEnabled()) "Traffic capture is active." else "Traffic capture is stopped.")
                    appendLine(if (manager.hasDeepCapture()) "PCAP packet snapshot: available (tcpdump). ${manager.captureLimitsSummary()}" else "PCAP packet snapshot: unavailable.")
                    appendLine(if (manager.hasEventLog()) "Timestamped packet event log: active/recent (header-only metadata ring)." else "Timestamped packet event log: unavailable on this device.")
                    appendLine(if (manager.hasHeaderCapture()) "Kernel header logging: available (iptables LOG)." else "Kernel header logging: unavailable on this device/kernel.")
                    appendLine(if (manager.hasPacketUidCapture()) "Per-packet UID tags: available on at least one address family." else "Per-packet UID tags: unavailable; socket/aggregate UID fallbacks only.")
                    appendLine(if (manager.hasUsageStatsAccess()) "Android Usage Access: granted (aggregate per-UID byte accounting available)." else "Android Usage Access: not granted (optional aggregate accounting unavailable).")
                    appendLine(manager.captureLimitsSummary())
                    appendLine("Socket UID/inode fallback: attempted where /proc/net exposes it; connection-level only.")
                    appendLine("Recent capture available: ${manager.hasRecentCapture()}.")
                })
                "capabilities" -> ToolResult(true, manager.capabilityReport())
                "storage" -> ToolResult(true, manager.storageReport())
                "apps" -> ToolResult(true, manager.listApps())
                "read", "events", "log" -> ToolResult(true, manager.read())
                else -> ToolResult(false, "Use action=status, capabilities, storage, apps, or read/events. Capabilities inspect actual root/kernel support; storage reports the current bounded PCAP/event rings.", "TRAFFIC_CAPTURE_ACTION_NOT_ALLOWED")
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.warn("TrafficCaptureTool", "Traffic inspection tool failed (${error.javaClass.simpleName}); packet content was not written to diagnostics.")
            val safeMessage = if (error is SecurityException) {
                "Android denied access to the traffic snapshot. Check Device Root (SU) permission and try again."
            } else {
                "Unable to read the traffic snapshot (${error.javaClass.simpleName}). Check root access and whether a recent capture is available."
            }
            ToolResult(false, safeMessage, "TRAFFIC_CAPTURE_READ_FAILED")
        }
    }
}
