package com.cndrih.oreshnik.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Base64
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Explicitly user-enabled accessibility controller. It exposes the foreground window's visible
 * accessibility hierarchy and performs requested actions; it is not a background screen recorder.
 */
class DeviceUseAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        current = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    suspend fun executeAction(args: Map<String, String>): String {
        val action = args["action"]?.lowercase().orEmpty()
        return when (action) {
            "launch_app" -> {
                val requested = args["app_name"]?.trim().orEmpty()
                if (requested.isBlank()) return "launch_app requires app_name."
                val target = packageManager.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
                    .mapNotNull { info ->
                        val label = runCatching { packageManager.getApplicationLabel(info).toString() }.getOrDefault("")
                        val launch = packageManager.getLaunchIntentForPackage(info.packageName)
                        if (launch != null && (label.equals(requested, true) ||
                                info.packageName.equals(requested, true) ||
                                info.packageName.endsWith(".$requested", true) ||
                                label.contains(requested, true))) Triple(info.packageName, label, launch) else null
                    }
                    .sortedWith(compareBy<Triple<String, String, android.content.Intent>> {
                        if (it.second.equals(requested, true) || it.first.equals(requested, true)) 0 else 1
                    }.thenBy { it.first })
                    .firstOrNull() ?: return "No launchable installed app matched '$requested'."
                target.third.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(target.third)
                kotlinx.coroutines.delay(450L)
                "Launched ${target.second} (${target.first}). Read the new screen before interacting with it."
            }
            "back" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) "Back action completed." else "Android rejected the Back action."
            "tap" -> {
                val x = args["x"]?.toFloatOrNull() ?: return "The tap action requires x and y screen-pixel coordinates."
                val y = args["y"]?.toFloatOrNull() ?: return "The tap action requires x and y screen-pixel coordinates."
                dispatchPath(Path().apply { moveTo(x, y) }, 90L, "Tap")
            }
            "swipe" -> {
                val x1 = args["x1"]?.toFloatOrNull() ?: return "Swipe requires x1, y1, x2 and y2 screen-pixel coordinates."
                val y1 = args["y1"]?.toFloatOrNull() ?: return "Swipe requires x1, y1, x2 and y2 screen-pixel coordinates."
                val x2 = args["x2"]?.toFloatOrNull() ?: return "Swipe requires x1, y1, x2 and y2 screen-pixel coordinates."
                val y2 = args["y2"]?.toFloatOrNull() ?: return "Swipe requires x1, y1, x2 and y2 screen-pixel coordinates."
                val duration = (args["duration_ms"]?.toLongOrNull() ?: 450L).coerceIn(80L, 1800L)
                dispatchPath(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, duration, "Swipe")
            }
            "type_text" -> {
                val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: return "No focused text input. Read the screen tree and select an editable field first."
                try {
                    if (!node.isEditable && !node.isFocusable) return "The focused node is not an editable input."
                    val text = args["text"].orEmpty().take(2000)
                    val payload = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, payload)) {
                        "Text entered into the focused input (${text.length} characters)."
                    } else "The focused input rejected text entry."
                } finally {
                    node.recycle()
                }
            }
            "scroll" -> {
                val root = rootInActiveWindow ?: return "No active window is available."
                val node = findMatching(root, args["selector"].orEmpty()) ?: findScrollable(root)
                if (node == null) {
                    root.recycle()
                    return "No matching or scrollable element was found."
                }
                try {
                    val direction = args["direction"]?.lowercase()
                    val scrollAction = if (direction == "up" || direction == "backward") {
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    } else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    if (node.performAction(scrollAction)) "Scroll action completed." else "The selected element rejected scrolling."
                } finally {
                    node.recycle()
                    root.recycle()
                }
            }
            "read_tree" -> readWindowTree()
            "find_node" -> {
                val root = rootInActiveWindow ?: return "No active window is available."
                val selector = args["selector"].orEmpty()
                if (selector.isBlank()) {
                    root.recycle()
                    return "find_node requires selector text, a content description, or a view ID."
                }
                val node = findMatching(root, selector) ?: run {
                    root.recycle()
                    return "No visible node matched: $selector"
                }
                try { describeNode(node) } finally {
                    node.recycle()
                    root.recycle()
                }
            }
            "click_node", "long_click_node", "set_node_text" -> {
                val root = rootInActiveWindow ?: return "No active window is available."
                val selector = args["selector"].orEmpty()
                if (selector.isBlank()) {
                    root.recycle()
                    return "$action requires a node selector."
                }
                val node = findMatching(root, selector) ?: run {
                    root.recycle()
                    return "No visible node matched: $selector"
                }
                try {
                    when (action) {
                        "click_node" -> if (node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            "Clicked node: ${describeNode(node)}"
                        } else "The selected node is not clickable or Android rejected the click."
                        "long_click_node" -> if (node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                            "Long-pressed node: ${describeNode(node)}"
                        } else "The selected node does not support long-click."
                        else -> {
                            if (!node.isEditable) return "The selected node is not editable."
                            val value = args["text"].orEmpty().take(2000)
                            val payload = Bundle().apply {
                                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                            }
                            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, payload)) {
                                "Updated editable node (${value.length} characters)."
                            } else "Android rejected the text update."
                        }
                    }
                } finally {
                    node.recycle()
                    root.recycle()
                }
            }
            else -> "Unsupported Device Use action: $action"
        }
    }

    /** Encodes a bounded screenshot directly in memory. No screenshot file is created. */
    suspend fun captureScreenshotDataUrl(maxSide: Int = 1600): String {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "Accessibility screenshots require Android 11 or newer; enable root for the screencap fallback."
        }
        return suspendCancellableCoroutine { continuation ->
            val callbackExecutor: Executor = ContextCompat.getMainExecutor(this)
            runCatching {
                takeScreenshot(Display.DEFAULT_DISPLAY, callbackExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        try {
                            val hardware = result.hardwareBuffer
                            try {
                                val hardwareBitmap = Bitmap.wrapHardwareBuffer(hardware, result.colorSpace)
                                    ?: error("Android returned an empty accessibility screenshot.")
                                val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    ?: error("Could not copy the screenshot into a readable bitmap.")
                                hardwareBitmap.recycle()
                                val scaled = scale(bitmap, maxSide)
                                val bytes = ByteArrayOutputStream().use { output ->
                                    scaled.compress(Bitmap.CompressFormat.JPEG, 78, output)
                                    output.toByteArray()
                                }
                                if (scaled !== bitmap) scaled.recycle()
                                bitmap.recycle()
                                check(bytes.isNotEmpty()) { "Screenshot encoding returned no image data." }
                                val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                                if (continuation.isActive) continuation.resume(dataUrl)
                            } finally { hardware.close() }
                        } catch (error: Exception) {
                            if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (continuation.isActive) continuation.resumeWith(Result.failure(IllegalStateException(
                            "Android accessibility screenshot failed (code $errorCode). A secure window or system restriction may block capture."
                        )))
                    }
                })
            }.onFailure { error ->
                if (continuation.isActive) continuation.resumeWith(Result.failure(error))
            }
        }
    }

    private suspend fun dispatchPath(path: Path, durationMs: Long, label: String): String =
        suspendCancellableCoroutine { continuation ->
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) continuation.resume("$label completed.")
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) continuation.resume("$label was cancelled by Android.")
                }
            }, null)
            if (!accepted && continuation.isActive) continuation.resume("$label was rejected by Android.")
        }

    private fun readWindowTree(maxNodes: Int = 240, maxDepth: Int = 12): String {
        val root = rootInActiveWindow ?: return "No active window is available. Unlock the device and open the screen to inspect."
        val output = StringBuilder()
        var count = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (count >= maxNodes || depth > maxDepth) return
            count++
            output.append("  ".repeat(depth)).append("- ").append(describeNode(node)).append('\n')
            for (index in 0 until node.childCount) {
                if (count >= maxNodes) break
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                try { visit(child, depth + 1) } finally { child.recycle() }
            }
        }
        try { visit(root, 0) } finally { root.recycle() }
        if (count >= maxNodes) output.append("[Tree truncated at $maxNodes visible nodes.]")
        return "Foreground accessibility tree ($count nodes, max depth $maxDepth):\n$output"
    }

    private fun findMatching(root: AccessibilityNodeInfo, selector: String): AccessibilityNodeInfo? {
        val query = selector.trim()
        if (query.isBlank()) return null
        var match: AccessibilityNodeInfo? = null
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (match != null || depth > 12) return
            val values = listOf(
                node.text?.toString().orEmpty(),
                node.contentDescription?.toString().orEmpty(),
                node.viewIdResourceName.orEmpty()
            )
            if (values.any { it.equals(query, true) || it.contains(query, true) }) {
                match = AccessibilityNodeInfo.obtain(node)
                return
            }
            for (index in 0 until node.childCount) {
                if (match != null) break
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                try { visit(child, depth + 1) } finally { child.recycle() }
            }
        }
        visit(root, 0)
        return match
    }

    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var match: AccessibilityNodeInfo? = null
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (match != null || depth > 12) return
            if (node.isScrollable && node.isEnabled) {
                match = AccessibilityNodeInfo.obtain(node)
                return
            }
            for (index in 0 until node.childCount) {
                if (match != null) break
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                try { visit(child, depth + 1) } finally { child.recycle() }
            }
        }
        visit(root, 0)
        return match
    }

    private fun describeNode(node: AccessibilityNodeInfo): String {
        val bounds = Rect().also(node::getBoundsInScreen)
        val text = if (node.isPassword) "[REDACTED_PASSWORD_FIELD]" else node.text?.toString().orEmpty()
        val description = node.contentDescription?.toString().orEmpty()
            .takeIf { it.isNotBlank() }?.let { " description=${it.take(180)}" }.orEmpty()
        val label = text.takeIf { it.isNotBlank() }?.let { " text=${it.take(180)}" }.orEmpty()
        return "class=${node.className?.toString()?.substringAfterLast('.') ?: "View"}$label$description " +
            "viewId=${node.viewIdResourceName.orEmpty()} bounds=[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}] " +
            "clickable=${node.isClickable} longClickable=${node.isLongClickable} editable=${node.isEditable} " +
            "scrollable=${node.isScrollable} enabled=${node.isEnabled} checked=${node.isChecked}"
    }

    private fun scale(source: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= maxSide) return source
        val ratio = maxSide.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            source,
            (source.width * ratio).toInt().coerceAtLeast(1),
            (source.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    companion object {
        @Volatile var current: DeviceUseAccessibilityService? = null
            private set
    }
}
