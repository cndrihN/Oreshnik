package com.cndrih.oreshnik.tools

/**
 * Confirmation policy for enabled tools whose arguments can mutate a local project,
 * change a remote website, or persist data on the device.
 *
 * The permission allow-list decides whether a tool may be used at all. This policy
 * independently decides whether this particular invocation still needs a fresh review.
 */
internal object LocalToolApprovalPolicy {
    private val mutatingWorkspaceFileActions = setOf(
        "write", "mkdir", "delete", "remove", "rename", "move", "copy", "restore", "extract",
        "stage_write", "stage_delete", "discard_changes"
    )
    private val mutatingBrowserActions = setOf(
        "click", "tap", "click_link", "fill_field", "select_option", "toggle_checkbox", "type_text",
        "download", "download_link"
    )

    fun requiresConfirmation(toolId: String, arguments: Map<String, String>): Boolean {
        val action = arguments["action"].orEmpty().trim().lowercase()
        return when (toolId) {
            "workspace_command" -> action in setOf("run", "pipeline")
            "workspace_build" -> true
            "workspace_files" -> action in mutatingWorkspaceFileActions
            "browser_use" -> action in mutatingBrowserActions
            else -> false
        }
    }
}

/** MCP annotation data is only a hint; high-risk verbs require confirmation even if a tool is Always allowed. */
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
