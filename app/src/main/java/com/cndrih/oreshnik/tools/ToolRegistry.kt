package com.cndrih.oreshnik.tools

import kotlinx.coroutines.CancellationException
import android.os.SystemClock
import com.cndrih.oreshnik.AppFileLogger
import java.util.UUID

data class ToolRegistryAudit(
    val registeredIds: List<String>,
    val missingRequiredIds: List<String>,
    val invalidDescriptors: List<String>
) {
    val healthy: Boolean get() = missingRequiredIds.isEmpty() && invalidDescriptors.isEmpty()
}

/** Only allow-listed tools execute; sensitive actions still require the normal in-app confirmation. */
class ToolRegistry(
    private val permissions: ToolPermissionStore,
    /** App-owned recovery callback. It must not replay unsafe or mutating requests. */
    private val failureRecovery: (suspend (String, ToolRequest, Exception) -> ToolResult?)? = null
) {
    private val tools = linkedMapOf<String, AgentTool>()

    @Synchronized
    fun register(tool: AgentTool) {
        require(tool.descriptor.id.isNotBlank()) { "Tool id cannot be blank" }
        require(!tools.containsKey(tool.descriptor.id)) { "Tool already registered: ${tool.descriptor.id}" }
        tools[tool.descriptor.id] = tool
    }

    @Synchronized fun unregister(toolId: String) { tools.remove(toolId) }
    @Synchronized fun find(toolId: String): AgentTool? = tools[toolId]
    @Synchronized fun list(): List<ToolDescriptor> = tools.values.map { it.descriptor }

    /** Verify registry completeness and descriptor validity after registration or a repair pass. */
    @Synchronized
    fun audit(requiredToolIds: Set<String>): ToolRegistryAudit {
        val startedAt = SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent(
            "ToolRegistry", "audit", "START",
            "registeredCount=" + tools.size + " requiredCount=" + requiredToolIds.size
        )
        val descriptors = tools.values.map { it.descriptor }
        val invalid = descriptors.mapNotNull { descriptor ->
            when {
                descriptor.id.isBlank() -> "blank-id"
                descriptor.name.isBlank() -> "${descriptor.id}:blank-name"
                descriptor.description.isBlank() -> "${descriptor.id}:blank-description"
                descriptor.permissionLabel.isBlank() -> "${descriptor.id}:blank-permission-label"
                else -> null
            }
        }.sorted()
        val result = ToolRegistryAudit(
            registeredIds = descriptors.map { it.id }.sorted(),
            missingRequiredIds = (requiredToolIds - tools.keys).sorted(),
            invalidDescriptors = invalid
        )
        AppFileLogger.functionEvent(
            "ToolRegistry", "audit", if (result.healthy) "HEALTHY" else "NEEDS_REPAIR",
            "registeredCount=" + result.registeredIds.size +
                " missingCount=" + result.missingRequiredIds.size +
                " invalidCount=" + result.invalidDescriptors.size +
                " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
        )
        return result
    }

    /**
     * Central execution boundary: every registered tool invocation gets a durable start and
     * terminal record. Only argument names and explicitly non-sensitive routing metadata are
     * recorded; argument values, command arguments, tool output and file contents are omitted.
     */
    suspend fun execute(toolId: String, request: ToolRequest): ToolResult {
        val invocationId = UUID.randomUUID().toString()
        val startedAt = SystemClock.elapsedRealtime()
        val tool = find(toolId)
        val argumentKeys = request.arguments.keys.sorted().joinToString(",").take(500)
        val action = request.arguments["action"]?.take(80)
        val commandPresent = toolId == "workspace_command" && !request.arguments["command"].isNullOrBlank()
        AppFileLogger.info(
            "ToolRun",
            "START id=$invocationId tool=$toolId name=${tool?.descriptor?.name ?: "unknown"} " +
                "argumentKeys=[$argumentKeys] action=${action ?: "-"} commandPresent=$commandPresent"
        )

        fun finish(result: ToolResult, status: String): ToolResult {
            val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
            val message = "END id=$invocationId tool=$toolId status=$status success=${result.success} " +
                "errorCode=${result.errorCode ?: "-"} durationMs=$elapsedMs outputChars=${result.output.length}"
            if (result.success) AppFileLogger.info("ToolRun", message)
            else AppFileLogger.warn("ToolRun", message)
            return result
        }

        suspend fun recover(error: Exception): ToolResult? {
            AppFileLogger.functionEvent(
                "ToolRepair", "recoveryCallback", "START",
                "invocationId=$invocationId tool=$toolId errorType=${error.javaClass.simpleName}"
            )
            return try {
                val recovered = failureRecovery?.invoke(toolId, request, error)
                AppFileLogger.functionEvent(
                    "ToolRepair", "recoveryCallback", if (recovered == null) "NO_RECOVERY" else "RESULT",
                    "invocationId=$invocationId tool=$toolId retrySuccess=${recovered?.success} retryErrorCode=${recovered?.errorCode ?: "-"}"
                )
                recovered
            } catch (cancelled: CancellationException) {
                AppFileLogger.functionEvent(
                    "ToolRepair", "recoveryCallback", "CANCELLED",
                    "invocationId=$invocationId tool=$toolId"
                )
                throw cancelled
            } catch (repairError: Exception) {
                AppFileLogger.functionEvent(
                    "ToolRepair", "recoveryCallback", "FAILED",
                    "invocationId=$invocationId tool=$toolId errorType=${repairError.javaClass.simpleName}"
                )
                AppFileLogger.warn(
                    "ToolRepair",
                    "Automatic recovery failed tool=$toolId type=${repairError.javaClass.simpleName}"
                )
                null
            }
        }

        if (tool == null) {
            if (!permissions.isGranted(toolId)) {
                return finish(
                    ToolResult(false, "Permission required: enable '" + toolId + "' in Tools settings before using it.", "permission_required"),
                    "permission_denied"
                )
            }
            val recovered = recover(IllegalStateException("Tool is not registered: $toolId"))
            return if (recovered != null) {
                finish(recovered, if (recovered.success) "recovered_missing_registration" else "repair_incomplete")
            } else {
                finish(ToolResult(false, "Tool not found", "tool_not_found"), "not_found")
            }
        }
        if (!permissions.isGranted(toolId)) {
            return finish(
                ToolResult(false, "Permission required: ${tool.descriptor.permissionLabel}", "permission_required"),
                "permission_denied"
            )
        }
        return try {
            val result = tool.execute(request)
            val code = result.errorCode.orEmpty().lowercase()
            // Validation, permission and domain-level failures must be returned to the model/user.
            // Broad suffix matching (for example *_failed) misclassified validation_failed as an
            // infrastructure fault and rebuilt the registry for every invalid create request.
            val infrastructureFailure = !result.success && shouldAttemptRegistryRecovery(toolId, code)
            if (!infrastructureFailure) {
                finish(result, if (result.success) "completed" else "tool_reported_failure")
            } else {
                val recovered = recover(IllegalStateException("Tool returned infrastructure error: $code"))
                if (recovered != null) {
                    AppFileLogger.info(
                        "ToolRepair",
                        "Automatic recovery completed tool=$toolId retrySuccess=${recovered.success} " +
                            "retryErrorCode=${recovered.errorCode ?: "-"}"
                    )
                    finish(recovered, if (recovered.success) "recovered" else "recovery_incomplete")
                } else {
                    finish(result, "infrastructure_failure")
                }
            }
        } catch (cancelled: CancellationException) {
            val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
            AppFileLogger.warn("ToolRun", "CANCELLED id=$invocationId tool=$toolId durationMs=$elapsedMs")
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.warn("ToolRun", "FAILED id=$invocationId tool=$toolId durationMs=" +
                (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L) +
                " type=${error.javaClass.simpleName}")
            // MCP profile CRUD is backed by its own persistent store. Rebuilding the entire
            // tool registry cannot repair that store and only causes the model to see the same
            // tool re-registered mid-turn. Surface the operation failure without registry churn.
            val recovered = if (shouldAttemptRegistryRecovery(toolId, "execution_failed")) recover(error) else null
            if (recovered != null) {
                AppFileLogger.info(
                    "ToolRepair",
                    "Automatic recovery completed tool=$toolId retrySuccess=${recovered.success} " +
                        "retryErrorCode=${recovered.errorCode ?: "-"}"
                )
                finish(recovered, if (recovered.success) "recovered" else "recovery_retry_failed")
            } else if (toolId == "mcp_profile_manager") {
                finish(
                    ToolResult(
                        false,
                        "The MCP profile operation failed unexpectedly. The tool registry was left unchanged and the action was not retried. Check MCP profile storage and try again.",
                        "profile_operation_failed"
                    ),
                    "profile_operation_failed"
                )
            } else {
                finish(ToolResult(false, error.message ?: "Tool execution failed", "execution_failed"), "exception")
            }
        }
    }
}
