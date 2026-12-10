package com.cndrih.oreshnik.tools

/**
 * Confirmation policy for enabled tools whose arguments can mutate a local project,
 * change a remote website, or persist data on the device.
 *
 * The permission allow-list decides whether a tool may be used at all. This policy
 * independently decides whether this particular invocation still needs a fresh review.
 */
internal object LocalToolApprovalPolicy {
    private val passiveWorkspaceFileActions = setOf("list", "read", "changes")
    private val passiveBrowserActions = setOf("inspect", "extract_page", "screenshot")
    private val passiveDeviceActions = setOf("read_tree", "find_node")

    /**
     * Sensitive local tools use an explicit read-only allow-list. Newly added actions
     * therefore require confirmation by default instead of silently inheriting access.
     */
    fun requiresConfirmation(toolId: String, arguments: Map<String, String>): Boolean {
        val action = arguments["action"].orEmpty().trim().lowercase()
        return when (toolId) {
            "workspace_tool_install" -> true
            "workspace_command" -> action !in setOf("capabilities", "preview_status")
            "workspace_build" -> true
            "workspace_files" -> action !in passiveWorkspaceFileActions
            "browser_use" -> action !in passiveBrowserActions
            "device_use" -> action !in passiveDeviceActions
            else -> false
        }
    }

    /**
     * Resolve every in-app confirmation source in one place. Unrestricted skips Oreshnik's
     * confirmation dialogs for tools that are already enabled, including connector-specific ASK
     * and sensitive local actions. A connector set to NEVER is still blocked by the caller before
     * this function is evaluated. Android runtime permissions and privileged-service consent are
     * enforced by Android and the relevant tool implementation, not by this UI policy.
     */
    fun shouldPrompt(
        toolId: String,
        arguments: Map<String, String>,
        unrestricted: Boolean,
        askEveryCall: Boolean,
        connectorAccessMode: String? = null
    ): Boolean {
        // Executable downloads always require fresh approval, including in Unrestricted mode.
        if (toolId == "workspace_tool_install") return true
        if (connectorAccessMode == "never") return false
        if (unrestricted) return false
        if (askEveryCall || toolId == "device_use" || connectorAccessMode == "ask") return true
        return requiresConfirmation(toolId, arguments)
    }
}

/** MCP annotation data is only a hint; high-risk verbs prompt in normal modes and are bypassed by explicit Unrestricted mode. */
internal object McpToolRiskPolicy {
    private val sensitiveVerbs = setOf(
        "send", "forward", "delete", "trash", "remove", "create", "update", "set", "add",
        "edit", "patch", "write", "upload", "download", "execute", "run", "deploy", "publish",
        "invite", "transfer", "payment", "purchase", "refund", "permission", "admin", "grant",
        "revoke", "unsubscribe", "share", "archive", "move", "copy", "modify", "submit", "cancel",
        "merge", "force", "filter", "push", "post", "put", "insert", "reply", "comment",
        "close", "reset", "kill"
    )

    fun requiresConfirmation(
        toolName: String,
        actionValues: List<String>,
        annotatedSensitive: Boolean
    ): Boolean {
        if (annotatedSensitive) return true
        val target = (listOf(toolName) + actionValues).joinToString(" ").lowercase()
        return sensitiveVerbs.any { marker ->
            Regex("(^|[^a-z0-9])" + Regex.escape(marker) + "([^a-z0-9]|$)")
                .containsMatchIn(target)
        }
    }
}
