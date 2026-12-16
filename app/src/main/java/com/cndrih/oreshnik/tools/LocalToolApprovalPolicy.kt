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
        if (toolId != "workspace_command") return false

        val action = arguments["action"].orEmpty().trim().lowercase()
        if (action !in setOf("run", "pipeline")) return false

        val command = arguments["command"].orEmpty().substringAfterLast('/').trim().lowercase()
        val rawArgs = arguments["args"].orEmpty()
        val stepsText = arguments["steps"].orEmpty()
        val operationText = "$command $rawArgs $stepsText"

        fun hasArgument(token: String): Boolean =
            Regex("(?i)(^|[^a-z0-9_-])" + Regex.escape(token) + "([^a-z0-9_-]|$)")
                .containsMatchIn(rawArgs)

        val highRiskVerbs = setOf("remove", "purge", "autoremove", "full-upgrade", "dist-upgrade")
        val directPackageMutation = when (command) {
            "apt", "apt-get" -> highRiskVerbs.any(::hasArgument)
            "dpkg" -> setOf("--remove", "--purge", "-r", "-p").any(::hasArgument)
            "pip", "pip3" -> hasArgument("uninstall")
            "python", "python3" -> hasArgument("-m") && hasArgument("pip") && hasArgument("uninstall")
            "npm" -> hasArgument("uninstall")
            "composer" -> hasArgument("remove") || (hasArgument("global") && hasArgument("update"))
            "apt-key", "add-apt-repository" -> true
            else -> false
        }

        // Package operations invoked through bash/sh, Python child processes or shell pipelines
        // are reviewed just like direct commands. These expressions are intentionally
        // conservative: a false positive asks the user to approve; a false negative could
        // silently remove packages from the persistent Ubuntu userspace.
        val shellPackageRemoval = Regex(
            """(?is)\bapt(?:-get)?\s+[^;&|]*?\b(?:remove|purge|autoremove|full-upgrade|dist-upgrade)\b|\bdpkg\s+[^;&|]*?(?:--remove|--purge|(?:^|\s)-r(?:\s|$)|(?:^|\s)-P(?:\s|$))|\bpip3?\s+[^;&|]*?\buninstall\b|\bpython3?\s+-m\s+pip3?\s+[^;&|]*?\buninstall\b|\bnpm\s+[^;&|]*?\buninstall\b|\bcomposer\s+(?:global\s+)?[^;&|]*?\bremove\b|\b(?:apt-key|add-apt-repository)\b"""
        ).containsMatchIn(operationText)

        // Pipeline arguments are serialized JSON. Require both a package-manager command
        // and a destructive package verb in the steps payload; this catches command+args
        // pairs even when the pipeline invokes a shell child rather than a top-level tool.
        val pipelinePackageManager = action == "pipeline" && Regex(
            """(?i)["']command["']\s*:\s*["'](?:apt|apt-get|dpkg|pip|pip3|python|python3|npm|composer|apt-key|add-apt-repository)["']"""
        ).containsMatchIn(stepsText)
        val pipelineDestructiveOperation = action == "pipeline" && Regex(
            """(?i)["'](?:remove|purge|autoremove|full-upgrade|dist-upgrade|uninstall|--remove|--purge|-r|-p)["']"""
        ).containsMatchIn(stepsText)
        val pipelineTrustChange = action == "pipeline" && Regex(
            """(?i)\b(?:apt-key|add-apt-repository)\b|/etc/apt/(?:sources\.list|sources\.list\.d|trusted\.gpg)|/usr/share/keyrings/"""
        ).containsMatchIn(stepsText)
        val pipelineHighRisk = (pipelinePackageManager && pipelineDestructiveOperation) || pipelineTrustChange

        val aptTrustPath = listOf(
            "/etc/apt/sources.list", "/etc/apt/sources.list.d/",
            "/etc/apt/trusted.gpg", "/usr/share/keyrings/"
        ).any { operationText.contains(it, ignoreCase = true) }
        val trustMutation = aptTrustPath && Regex(
            """(?i)\b(?:tee|sed\s+-i|cp|mv|rm|install|gpg)\b|>\s*/etc/apt/"""
        ).containsMatchIn(operationText)

        return directPackageMutation || shellPackageRemoval || pipelineHighRisk || trustMutation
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
