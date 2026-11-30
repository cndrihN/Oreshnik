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


class DeviceUseTool : AgentTool {
    override val descriptor = ToolDescriptor("device_use", "Device Use", "Perform user-approved Android tap, swipe, scroll, Back and text-entry actions. Coordinates are screen pixels.", "Control Android device with approved accessibility actions")
    override suspend fun execute(request: ToolRequest): ToolResult {
        val service = com.cndrih.oreshnik.device.DeviceUseAccessibilityService.current
            ?: return ToolResult(false, "Enable AI-CN in Android Settings > Accessibility before using Device Use.", "ACCESSIBILITY_DISABLED")
        val output = service.executeAction(request.arguments)
        return ToolResult(!output.startsWith("Unsupported") && !output.startsWith("No active") && !output.startsWith("No focused"), output)
    }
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
