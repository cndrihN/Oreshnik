package com.cndrih.oreshnik.tools

import kotlinx.coroutines.CancellationException
import android.os.SystemClock
import com.cndrih.oreshnik.AppFileLogger
import java.util.UUID

/** Tools run unless the user switched them off; sensitive tools still confirm each call in the UI. */
class ToolRegistry(private val permissions: ToolPermissionStore) {
    private val tools = linkedMapOf<String, AgentTool>()

    fun register(tool: AgentTool) {
        require(tool.descriptor.id.isNotBlank()) { "Tool id cannot be blank" }
        require(!tools.containsKey(tool.descriptor.id)) { "Tool already registered: ${tool.descriptor.id}" }
        tools[tool.descriptor.id] = tool
    }

    fun unregister(toolId: String) { tools.remove(toolId) }
    fun find(toolId: String): AgentTool? = tools[toolId]
    fun list(): List<ToolDescriptor> = tools.values.map { it.descriptor }

    /**
     * Central execution boundary: every registered tool invocation gets a durable start and
     * terminal record. Only argument names and explicitly non-sensitive routing metadata are
     * recorded; argument values, command arguments, tool output and file contents are omitted.
     */
    suspend fun execute(toolId: String, request: ToolRequest): ToolResult {
        val invocationId = UUID.randomUUID().toString()
        val startedAt = SystemClock.elapsedRealtime()
        val tool = tools[toolId]
        val argumentKeys = request.arguments.keys.sorted().joinToString(",").take(500)
        val action = request.arguments["action"]?.take(80)
        val command = if (toolId == "workspace_command") request.arguments["command"]?.take(80) else null
        AppFileLogger.info(
            "ToolRun",
            "START id=$invocationId tool=$toolId name=${tool?.descriptor?.name ?: "unknown"} " +
                "argumentKeys=[$argumentKeys] action=${action ?: "-"} command=${command ?: "-"}"
        )

        fun finish(result: ToolResult, status: String): ToolResult {
            val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
            val message = "END id=$invocationId tool=$toolId status=$status success=${result.success} " +
                "errorCode=${result.errorCode ?: "-"} durationMs=$elapsedMs outputChars=${result.output.length}"
            if (result.success) AppFileLogger.info("ToolRun", message)
            else AppFileLogger.warn("ToolRun", message)
            return result
        }

        if (tool == null) {
            return finish(ToolResult(false, "Tool not found", "tool_not_found"), "not_found")
        }
        if (!permissions.isGranted(toolId)) {
            return finish(
                ToolResult(false, "Permission required: ${tool.descriptor.permissionLabel}", "permission_required"),
                "permission_denied"
            )
        }
        return try {
            finish(tool.execute(request), "completed")
        } catch (cancelled: CancellationException) {
            val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
            AppFileLogger.warn("ToolRun", "CANCELLED id=$invocationId tool=$toolId durationMs=$elapsedMs")
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.error("ToolRun", "FAILED id=$invocationId tool=$toolId durationMs=" +
                (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L) +
                " type=${error.javaClass.simpleName}", error)
            finish(ToolResult(false, error.message ?: "Tool execution failed", "execution_failed"), "exception")
        }
    }
}
