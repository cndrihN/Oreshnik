package com.cndrih.oreshnik.agents

import org.json.JSONArray

/** Classifies requests that need coordinated specialist execution before project-changing work. */
internal object WorkspaceTaskPolicy {
    private val projectTargets = listOf(
        "project", "repository", "repo", "application", "app", "android", "android app", "apk",
        "website", "web site", "webpage", "site", "web app", "web application", "backend", "frontend",
        "full stack", "mobile", "service", "api", "database",
        "module", "codebase", "source code", "toolchain", "runtime", "binary", "decompiler",
        "erp", "system", "integration", "package"
    )
    private val substantialActions = listOf(
        "create", "creating", "creation", "build", "building", "clone", "cloning",
        "decompile", "decompiling", "compile", "compiling", "implement", "implementing",
        "develop", "developing", "refactor", "refactoring", "migrate", "migrating",
        "upgrade", "upgrading", "rewrite", "rewriting", "integrate", "integrating",
        "deploy", "deploying", "package", "packaging", "install", "installing",
        "configure", "configuring", "generate", "generating", "scaffold", "scaffolding",
        "port", "audit", "repair", "fix", "test", "testing", "release"
    )
    private val explicitLargeTaskMarkers = listOf(
        "from scratch", "end-to-end", "end to end", "full project", "entire project", "whole project",
        "entire repository", "whole repository", "multiple modules", "multiple files", "complete application",
        "complete website", "production ready", "production-ready", "all modules", "all features"
    )

    /** Large build/create/clone/decompile/compile and multi-workstream tasks require a real swarm. */
    fun requiresSwarm(request: String): Boolean {
        val normalized = request.lowercase().replace(Regex("\\s+"), " ").trim()
        if (normalized.isBlank()) return false
        if (explicitLargeTaskMarkers.any(normalized::contains)) return true

        val hasAction = substantialActions.any { word ->
            Regex("(^|[^a-z0-9])" + Regex.escape(word) + "([^a-z0-9]|$)").containsMatchIn(normalized)
        }
        val hasProjectTarget = projectTargets.any(normalized::contains)
        if (hasAction && hasProjectTarget) return true

        val coordinatedActionCount = substantialActions.count { word ->
            Regex("(^|[^a-z0-9])" + Regex.escape(word) + "([^a-z0-9]|$)").containsMatchIn(normalized)
        }
        val conjunctionCount = Regex("\\b(and|then|also|plus|along with)\\b").findAll(normalized).count()
        return normalized.length >= 220 && coordinatedActionCount >= 2 && conjunctionCount >= 2
    }

    /**
     * Read-only discovery may happen before delegation. Project mutation, build/compile, clone,
     * installation and preview-start operations are blocked until the required swarm succeeds.
     */
    fun requiresSwarmBeforeWorkspaceExecution(
        exposedToolName: String,
        arguments: Map<String, String>
    ): Boolean = when (exposedToolName) {
        "workspace_files" -> arguments["action"].orEmpty().trim().lowercase() !in
            setOf("list", "read", "changes")
        "workspace_build", "workspace_command_pipeline", "workspace_tool_install" -> true
        "workspace_preview_control" -> arguments["action"].orEmpty().trim().lowercase() == "preview_start"
        "workspace_command_run" -> !isReadOnlyCommand(
            arguments["command"].orEmpty(),
            arguments["args"].orEmpty()
        )
        "browser_use" -> arguments["action"].orEmpty().trim().lowercase() in setOf(
            "click", "tap", "click_link", "type_text", "fill_field", "select_option",
            "toggle_checkbox", "submit_form", "sign_in", "download", "download_link"
        )
        "root_shell" -> true
        "device_use" -> arguments["action"].orEmpty().trim().lowercase() !in
            setOf("read_tree", "find_node", "list_apps", "screenshot", "app_info")
        else -> false
    }

    private fun isReadOnlyCommand(command: String, rawArgs: String): Boolean {
        val name = command.trim().lowercase()
        val args = runCatching { JSONArray(rawArgs) }.getOrNull()?.let { array ->
            (0 until array.length()).map { array.optString(it).lowercase() }
        } ?: rawArgs.trim().split(Regex("\\s+")).filter { it.isNotBlank() }

        if (name == "find") {
            return args.none { it in FIND_MUTATION_OPTIONS }
        }
        if (name in READ_ONLY_COMMANDS) return true
        if (name != "git") return false

        val subcommandIndex = args.indexOfFirst { !it.startsWith("-") }
        if (subcommandIndex < 0) return false
        val subcommand = args[subcommandIndex]
        val options = args.drop(subcommandIndex + 1)
        val hasOutputOption = options.any {
            it == "--output" || it.startsWith("--output=") || it == "-o"
        }
        if (hasOutputOption) return false
        return when (subcommand) {
            "status", "log", "diff", "show", "rev-parse", "ls-files", "describe", "blame", "shortlog" -> true
            "branch" -> options.all { it in READ_ONLY_BRANCH_OPTIONS || it.startsWith("--sort=") }
            "remote" -> options.all { it in setOf("-v", "--verbose") }
            "tag" -> options.all { it in READ_ONLY_TAG_OPTIONS || it.startsWith("--sort=") }
            else -> false
        }
    }

    private val FIND_MUTATION_OPTIONS = setOf("-delete", "-exec", "-execdir", "-ok", "-okdir", "-fprint", "-fprintf")
    private val READ_ONLY_BRANCH_OPTIONS = setOf("-a", "--all", "-r", "--remotes", "-l", "--list", "--show-current", "-v", "-vv", "--verbose")
    private val READ_ONLY_TAG_OPTIONS = setOf("-l", "--list", "-n", "-v", "--verbose")
    private val READ_ONLY_COMMANDS = setOf(
        "pwd", "ls", "dir", "fd", "rg", "grep", "cat", "head", "tail", "file",
        "stat", "du", "df", "which", "whoami", "uname", "date"
    )
}
