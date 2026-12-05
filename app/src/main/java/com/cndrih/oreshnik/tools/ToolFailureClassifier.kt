package com.cndrih.oreshnik.tools

/**
 * A failed tool result is not necessarily an infrastructure failure.
 *
 * Validation errors, permission denials, rejected browser actions and ordinary resource
 * conflicts are expected tool outcomes; rebuilding the registry after them can hide the
 * actual error and trigger a repair/retry loop. Keep recovery limited to explicit infrastructure
 * codes emitted by Oreshnik's tool/runtime layer.
 */
/**
 * Registry reconstruction only helps when the registry itself or a local runtime is broken.
 * MCP profile operations use a live SharedPreferences-backed store; rebuilding the registry
 * cannot repair a profile read/write failure and causes the model-visible re-registration loop.
 * A genuinely missing registration is handled separately by ToolRegistry's missing-tool path.
 */
internal fun shouldAttemptRegistryRecovery(toolId: String, errorCode: String?): Boolean {
    if (toolId == "mcp_profile_manager") return false
    return isInfrastructureToolFailure(errorCode)
}

internal fun isInfrastructureToolFailure(errorCode: String?): Boolean {
    val code = errorCode.orEmpty().trim().lowercase()
    if (code.isBlank()) return false
    return code in setOf(
        "execution_failed",
        "tool_not_found",
        "tool_internal_error",
        "runtime_unavailable",
        "runtime_missing",
        "registry_inconsistent",
        "tool_exception",
        "tool_repair_missing",
        "tool_retry_failed",
        "tool_initialization_failed",
        "tool_registration_failed"
    ) || code.startsWith("infrastructure_") ||
        code.startsWith("runtime_") ||
        code.startsWith("registry_")
}
