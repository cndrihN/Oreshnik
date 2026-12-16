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
     * Operations that can remove packages, perform a distribution-level package change,
     * or modify APT trust configuration always need fresh approval, including in Unrestricted mode.
     */
    private fun requiresMandatoryPackageReview(toolId: String, arguments: Map<String, String>): Boolean {
        if (toolId != "workspace_command" || arguments["action"].orEmpty().trim().lowercase() != "run") return false

        val command = arguments["command"].orEmpty().substringAfterLast('/').trim().lowercase()
        val rawArgs = arguments["args"].orEmpty()
        val parsedArgs = Regex("\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"")
            .findAll(rawArgs)
            .map { it.groupValues[1].replace("\\\\\"", "\\\"").replace("\\\\\\", "\\\\") }
            .toList()
            .ifEmpty { rawArgs.trim().split(Regex("\\s+")).filter { it.isNotBlank() } }
        val normalized = parsedArgs.map { it.trim().lowercase() }
        val shellText = (listOf(command) + parsedArgs).joinToString(" ")
        val highRiskVerbs = setOf("remove", "purge", "autoremove", "full-upgrade", "dist-upgrade")

        val directPackageMutation = when (command) {
            "apt", "apt-get" -> normalized.any { it in highRiskVerbs }
            "dpkg" -> normalized.any { it in setOf("--remove", "--purge", "-r", "-p") }
            "pip", "pip3" -> "uninstall" in normalized
            "python", "python3" -> normalized.take(2) == listOf("-m", "pip") && "uninstall" in normalized.drop(2)
            "npm" -> "uninstall" in normalized
            "composer" -> "remove" in normalized || (normalized.firstOrNull() == "global" && normalized.drop(1).any { it in setOf("remove", "update") })
            "apt-key", "add-apt-repository" -> true
            else -> false
        }
        if (directPackageMutation) return true

        // Catch common shell-mediated destructive package operations and APT trust changes.
        val shellRemoval = Regex(
            """(?i)\bapt(?:-get)?\s+[^\n;&|]*?\b(?:remove|purge|autoremove|full-upgrade|dist-upgrade)\b|\bdpkg\s+[^\n;&|]*?(?:--remove|--purge|(?:^|\s)-r(?:\s|$)|(?:^|\s)-P(?:\s|$))|\b(?:apt-key|add-apt-repository)\b"""
        ).containsMatchIn(shellText)
        val aptTrustPath = listOf(
            "/etc/apt/sources.list", "/etc/apt/sources.list.d/",
            "/etc/apt/trusted.gpg", "/usr/share/keyrings/"
        ).any { shellText.contains(it, ignoreCase = true) }
        val trustMutation = aptTrustPath && Regex("""(?i)\b(?:tee|sed\s+-i|cp|mv|rm|install|gpg)\b|>\s*/etc/apt/""")
            .containsMatchIn(shellText)
        return shellRemoval || trustMutation
    }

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
     * Unrestricted skips ordinary confirmation dialogs, but mandatory package-risk approval remains.
     */
    fun shouldPrompt(
        toolId: String,
        arguments: Map<String, String>,
        unrestricted: Boolean,
        askEveryCall: Boolean,
        connectorAccessMode: String? = null
    ): Boolean {
        if (toolId == "workspace_tool_install" || requiresMandatoryPackageReview(toolId, arguments)) return true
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
