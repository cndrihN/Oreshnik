package com.cndrih.oreshnik.tools

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ListBranchCommand
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.StoredConfig
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.transport.URIish
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Git command bridge backed by Eclipse JGit.
 *
 * Runs Git operations in-process, so Oreshnik does not depend on a Termux installation,
 * a native executable, or an ABI-specific Git build.
 */
class EmbeddedGitRunner(
    private val project: File,
    private val cancellation: AtomicBoolean? = null,
    private val globalConfigFile: File = File(
        System.getProperty("user.home").orEmpty().ifBlank { "." },
        ".gitconfig"
    )
) {
    private class GitExecutionCancelledException : RuntimeException("Git operation cancelled.")

    private fun isCancellationRequested(): Boolean =
        cancellation?.get() == true || Thread.currentThread().isInterrupted

    private fun checkNotCancelled() {
        if (isCancellationRequested()) throw GitExecutionCancelledException()
    }

    private fun progressMonitor(): ProgressMonitor = object : ProgressMonitor {
        override fun start(totalTasks: Int) = Unit
        override fun beginTask(title: String, totalWork: Int) {
            checkNotCancelled()
        }
        override fun update(completed: Int) {
            checkNotCancelled()
        }
        override fun endTask() {
            checkNotCancelled()
        }
        override fun isCancelled(): Boolean = isCancellationRequested()
        override fun showDuration(enabled: Boolean) = Unit
    }
    fun execute(arguments: List<String>): ToolResult {
        if (arguments.isEmpty() || arguments.first() in setOf("--help", "-h", "help")) {
            return ToolResult(true, helpText())
        }

        val command = arguments.first().lowercase()
        val args = arguments.drop(1)
        return try {
            checkNotCancelled()
            val result = when (command) {
                "--version", "version" -> ToolResult(true, "git version 7.8.1.202611041320-r (Eclipse JGit; pure Java Git command subset)")
                "init" -> initRepository()
                "clone" -> cloneRepository(args)
                "status" -> withRepository { git -> status(git, args) }
                "add" -> withRepository { git -> add(git, args) }
                "commit" -> withRepository { git -> commit(git, args) }
                "log" -> withRepository { git -> log(git, args) }
                "branch" -> withRepository { git -> branch(git, args) }
                "checkout", "switch" -> withRepository { git -> checkout(git, args, command == "switch") }
                "diff" -> withRepository { git -> diff(git, args) }
                "remote" -> withRepository { git -> remote(git, args) }
                "fetch" -> withRepository { git -> fetch(git, args) }
                "pull" -> withRepository { git -> pull(git, args) }
                "push" -> withRepository { git -> push(git, args) }
                "config" -> withRepository { git -> config(git, args) }
                "reset" -> withRepository { git -> reset(git, args) }
                "rm" -> withRepository { git -> remove(git, args) }
                "tag" -> withRepository { git -> tag(git, args) }
                "rev-parse" -> withRepository { git -> revParse(git, args) }
                "show" -> withRepository { git -> show(git, args) }
                else -> ToolResult(false, "Git subcommand '$command' is not available in Oreshnik's embedded Git runtime.\n\n" + helpText(), "git_subcommand_unsupported")
            }
            if (isCancellationRequested()) ToolResult(false, "Git operation was cancelled.", "git_execution_cancelled") else result
        } catch (error: Exception) {
            if (isCancellationRequested() || error is GitExecutionCancelledException) {
                ToolResult(false, "Git operation was cancelled.", "git_execution_cancelled")
            } else {
                val message = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                ToolResult(false, "git $command failed: $message", "git_command_failed")
            }
        }
    }

    private fun initRepository(): ToolResult {
        val git = Git.init().setDirectory(project).call()
        git.close()
        return ToolResult(true, "Initialized empty Git repository in ${File(project, ".git").absolutePath}")
    }

    private fun cloneRepository(args: List<String>): ToolResult {
        val url = args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return ToolResult(false, "Usage: git clone <https-url> [directory]", "git_invalid_arguments")
        require(url.startsWith("https://", true) || url.startsWith("http://", true)) {
            "Embedded Git currently supports HTTPS/HTTP clone URLs. SSH remotes are not bundled."
        }
        val requestedDirectory = args.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: url.substringAfterLast('/').removeSuffix(".git").ifBlank { "repository" }
        val destination = File(project, requestedDirectory).canonicalFile
        require(destination.path.startsWith(project.canonicalFile.path + File.separator)) {
            "Clone destination must remain inside the selected Oreshnik project folder."
        }
        require(!destination.exists() || destination.list()?.isEmpty() == true) {
            "Clone destination already exists and is not empty: ${destination.relativeTo(project.canonicalFile).path}"
        }
        destination.parentFile?.mkdirs()
        checkNotCancelled()
        val git = Git.cloneRepository()
            .setURI(url)
            .setDirectory(destination)
            .setProgressMonitor(progressMonitor())
            .call()
        git.close()
        return ToolResult(true, "Cloned $url into ${destination.absolutePath}")
    }

    private inline fun withRepository(block: (Git) -> ToolResult): ToolResult {
        val git = try {
            Git.open(project)
        } catch (error: Exception) {
            return ToolResult(false, "No Git repository found in ${project.absolutePath}. Run 'git init' or 'git clone' first.", "git_repository_missing")
        }
        return try {
            block(git)
        } finally {
            git.close()
        }
    }

    private fun status(git: Git, args: List<String>): ToolResult {
        val status = git.status().call()
        val branch = runCatching { git.repository.branch }.getOrDefault("(unborn)")
        if (args.contains("--short") || args.contains("-s")) {
            val rows = buildList {
                status.added.forEach { add("A  $it") }
                status.changed.forEach { add("M  $it") }
                status.removed.forEach { add("D  $it") }
                status.modified.forEach { add(" M $it") }
                status.missing.forEach { add(" D $it") }
                status.untracked.forEach { add("?? $it") }
                status.conflicting.forEach { add("UU $it") }
            }
            return ToolResult(true, rows.sorted().joinToString("\n").ifBlank { "Working tree clean." })
        }
        val output = buildString {
            appendLine("On branch $branch")
            if (status.isClean) {
                appendLine("Working tree clean")
            } else {
                fun section(title: String, entries: Set<String>) {
                    if (entries.isNotEmpty()) {
                        appendLine()
                        appendLine("$title:")
                        entries.sorted().forEach { appendLine("  $it") }
                    }
                }
                section("Changes to be committed", status.added + status.changed + status.removed)
                section("Changes not staged for commit", status.modified + status.missing)
                section("Untracked files", status.untracked)
                section("Conflicts", status.conflicting)
            }
        }
        return ToolResult(true, output.trim())
    }

    private fun add(git: Git, args: List<String>): ToolResult {
        val paths = args.filterNot { it.startsWith("-") }
        if (paths.isEmpty() && args.none { it == "-A" || it == "--all" }) {
            return ToolResult(false, "Usage: git add <file-or-folder> [more paths], or git add -A", "git_invalid_arguments")
        }
        val patterns = if (args.any { it == "-A" || it == "--all" }) listOf(".") else paths
        patterns.forEach { git.add().addFilepattern(it).call() }
        return ToolResult(true, "Staged: " + patterns.joinToString(", "))
    }

    private fun commit(git: Git, args: List<String>): ToolResult {
        val messageIndex = args.indexOfFirst {
            it == "-m" || it == "--message" ||
                (it.startsWith("-") && !it.startsWith("--") && it.length > 2 && it.drop(1).contains('m'))
        }
        if (messageIndex < 0) {
            return ToolResult(false, "Usage: git commit -m \"commit message\" or git commit -am \"commit message\". Configure user.name and user.email first with git config.", "git_invalid_arguments")
        }
        val messageFlag = args[messageIndex]
        val hasInlineMessage = messageFlag.startsWith("-") && !messageFlag.startsWith("--") &&
            messageFlag.length > 2 && messageFlag.drop(1).contains('m')
        val inlineMessage = if (hasInlineMessage) messageFlag.substring(messageFlag.indexOf('m') + 1).takeIf { it.isNotBlank() } else null
        val message = inlineMessage ?: args.getOrNull(messageIndex + 1)
            ?: return ToolResult(false, "A commit message is required after -m/-am.", "git_invalid_arguments")
        val includeTrackedChanges = args.any {
            it == "-a" || it == "--all" ||
                (it.startsWith("-") && !it.startsWith("--") && it.length > 2 && it.drop(1).contains('a'))
        }
        val localConfig = git.repository.config
        val globalConfig = loadGlobalConfig()
        val authorName = localConfig.getString("user", null, "name")
            ?: globalConfig.getString("user", null, "name")
        val authorEmail = localConfig.getString("user", null, "email")
            ?: globalConfig.getString("user", null, "email")
        val command = git.commit()
            .setMessage(message)
            .setAll(includeTrackedChanges)
        if (!authorName.isNullOrBlank() && !authorEmail.isNullOrBlank()) {
            command.setAuthor(authorName, authorEmail)
            command.setCommitter(authorName, authorEmail)
        }
        val commit = command.call()
        return ToolResult(true, "Committed " + commit.id.abbreviate(12).name() + ": " + commit.shortMessage)
    }

    private fun log(git: Git, args: List<String>): ToolResult {
        val maxIndex = args.indexOf("--max-count")
        val max = if (maxIndex >= 0) args.getOrNull(maxIndex + 1)?.toIntOrNull() ?: 20 else 20
        val commits = git.log().setMaxCount(max.coerceIn(1, 100)).call().toList()
        if (commits.isEmpty()) return ToolResult(true, "No commits yet.")
        return ToolResult(true, commits.joinToString("\n\n") { commit ->
            buildString {
                append("commit ").append(commit.id.name)
                append("\nAuthor: ").append(commit.authorIdent.name).append(" <").append(commit.authorIdent.emailAddress).append(">")
                append("\nDate:   ").append(commit.authorIdent.getWhenAsInstant())
                append("\n\n    ").append(commit.fullMessage.trim().replace("\n", "\n    "))
            }
        })
    }

    private fun branch(git: Git, args: List<String>): ToolResult {
        if (args.firstOrNull() == "-d" || args.firstOrNull() == "-D") {
            val name = args.getOrNull(1) ?: return ToolResult(false, "Usage: git branch -d <name>", "git_invalid_arguments")
            git.branchDelete().setBranchNames(name).setForce(args.first() == "-D").call()
            return ToolResult(true, "Deleted branch $name")
        }
        val create = args.firstOrNull()?.takeIf { !it.startsWith("-") }
        if (create != null) {
            git.branchCreate().setName(create).call()
            return ToolResult(true, "Created branch $create")
        }
        val current = runCatching { git.repository.branch }.getOrDefault("")
        val refs = git.branchList().apply { if (args.contains("-a") || args.contains("--all")) setListMode(ListBranchCommand.ListMode.ALL) }.call()
        return ToolResult(true, refs.joinToString("\n") { ref ->
            val name = Repository.shortenRefName(ref.name)
            (if (name == current) "* " else "  ") + name
        }.ifBlank { "No branches found." })
    }

    private fun checkout(git: Git, args: List<String>, isSwitch: Boolean): ToolResult {
        if (args.isEmpty()) return ToolResult(false, "Usage: git checkout <branch> | git checkout -b <new-branch> | git checkout -- <path>", "git_invalid_arguments")
        if (!isSwitch && args.first() == "--") {
            val paths = args.drop(1)
            if (paths.isEmpty()) return ToolResult(false, "Usage: git checkout -- <path> [more paths]", "git_invalid_arguments")
            val restore = git.checkout().setStartPoint(Constants.HEAD)
            paths.forEach(restore::addPath)
            restore.call()
            return ToolResult(true, "Restored working-tree paths from HEAD: " + paths.joinToString(", "))
        }
        val create = args.first() == "-b" || (isSwitch && args.first() == "-c")
        val name = if (create) args.getOrNull(1) else args.first()
        if (name.isNullOrBlank()) return ToolResult(false, "A branch name is required.", "git_invalid_arguments")
        val command = git.checkout().setName(name).setCreateBranch(create)
        if (create) args.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { startPoint -> command.setStartPoint(startPoint) }
        command.call()
        return ToolResult(true, if (create) "Switched to a new branch '" + name + "'" else "Switched to branch '" + name + "'")
    }

    private fun diff(git: Git, args: List<String>): ToolResult {
        val output = ByteArrayOutputStream()
        git.diff().setCached(args.contains("--cached") || args.contains("--staged")).setOutputStream(output).call()
        return ToolResult(true, output.toString(Charsets.UTF_8.name()).ifBlank { "No differences." })
    }

    private fun remote(git: Git, args: List<String>): ToolResult {
        when (args.firstOrNull()) {
            null, "-v", "--verbose" -> {
                val remotes = git.remoteList().call()
                return ToolResult(true, remotes.joinToString("\n") { remote ->
                    val fetch = remote.getURIs().joinToString(", ")
                    val push = remote.getPushURIs().joinToString(", ").ifBlank { fetch }
                    "${remote.getName()}\t$fetch (fetch)\n${remote.getName()}\t$push (push)"
                }.ifBlank { "No remotes configured." })
            }
            "add" -> {
                val name = args.getOrNull(1)
                val url = args.getOrNull(2)
                require(!name.isNullOrBlank() && !url.isNullOrBlank()) { "Usage: git remote add <name> <https-url>" }
                require(url.startsWith("https://", true) || url.startsWith("http://", true)) {
                    "Only HTTPS/HTTP remotes are supported by embedded Git; SSH URLs are not bundled."
                }
                git.remoteAdd().setName(name).setUri(URIish(url)).call()
                return ToolResult(true, "Added remote '$name' -> $url")
            }
            "remove", "rm" -> {
                val name = args.getOrNull(1) ?: return ToolResult(false, "Usage: git remote remove <name>", "git_invalid_arguments")
                git.remoteRemove().setRemoteName(name).call()
                return ToolResult(true, "Removed remote '$name'")
            }
            else -> return ToolResult(false, "Supported remote actions: list, add, remove.", "git_invalid_arguments")
        }
    }

    private fun fetch(git: Git, args: List<String>): ToolResult {
        val remote = args.firstOrNull() ?: Constants.DEFAULT_REMOTE_NAME
        checkNotCancelled()
        git.fetch().setRemote(remote).setProgressMonitor(progressMonitor()).call()
        return ToolResult(true, "Fetched from '$remote'.")
    }

    private fun pull(git: Git, args: List<String>): ToolResult {
        val remote = args.firstOrNull() ?: Constants.DEFAULT_REMOTE_NAME
        checkNotCancelled()
        val result = git.pull().setRemote(remote).setProgressMonitor(progressMonitor()).call()
        return ToolResult(result.isSuccessful, if (result.isSuccessful) "Pulled from '$remote'." else "Pull from '$remote' did not complete successfully.", if (result.isSuccessful) null else "git_pull_failed")
    }

    private fun push(git: Git, args: List<String>): ToolResult {
        val remote = args.firstOrNull() ?: Constants.DEFAULT_REMOTE_NAME
        checkNotCancelled()
        val results = git.push().setRemote(remote).setProgressMonitor(progressMonitor()).call()
        val updates = results.flatMap { it.remoteUpdates }
        val rejected = updates.filter { it.status.name.contains("REJECT") || it.status.name.contains("NONFASTFORWARD") }
        return if (rejected.isEmpty()) {
            ToolResult(true, "Pushed to '$remote'. " + updates.joinToString { "${it.remoteName}: ${it.status}" })
        } else {
            ToolResult(false, "Push to '$remote' was rejected: " + rejected.joinToString { "${it.remoteName}: ${it.status}" }, "git_push_rejected")
        }
    }

    private fun loadGlobalConfig(): StoredConfig =
        FileBasedConfig(null, globalConfigFile, FS.DETECTED).apply {
            if (globalConfigFile.isFile) load()
        }

    private fun config(git: Git, args: List<String>): ToolResult {
        val global = args.contains("--global")
        val values = args.filterNot { it == "--local" || it == "--global" }
        val config: StoredConfig = if (global) loadGlobalConfig() else git.repository.config
        if (values.isEmpty() || values.first() == "--list" || values.first() == "-l") {
            val lines = config.sections.flatMap { section ->
                config.getNames(section).map { key -> "$section.$key=${config.getString(section, null, key).orEmpty()}" }
            }
            val scope = if (global) "global" else "local"
            return ToolResult(true, lines.joinToString("\n").ifBlank { "No $scope Git configuration values." })
        }
        val key = values.first()
        require(key.contains('.') && key.substringBefore('.').matches(Regex("[A-Za-z][A-Za-z0-9-]*"))) {
            "Use a qualified key such as user.name or user.email."
        }
        val section = key.substringBefore('.')
        val name = key.substringAfter('.')
        if (values.size == 1) {
            val value = config.getString(section, null, name)
                ?: return ToolResult(false, "Git config '$key' is not set.", "git_config_missing")
            return ToolResult(true, value)
        }
        require(values.size == 2) { "Usage: git config [--global] user.name | git config [--global] user.name \"Your Name\"" }
        config.setString(section, null, name, values[1])
        config.save()
        return ToolResult(true, "Set " + (if (global) "global" else "local") + " Git config " + key + ".")
    }

    private fun reset(git: Git, args: List<String>): ToolResult {
        val mode = when {
            args.contains("--hard") -> ResetCommand.ResetType.HARD
            args.contains("--soft") -> ResetCommand.ResetType.SOFT
            else -> ResetCommand.ResetType.MIXED
        }
        val separator = args.indexOf("--")
        val positional = args.filterNot { it.startsWith("-") }
        val ref = positional.firstOrNull() ?: Constants.HEAD
        val paths = if (separator >= 0) args.drop(separator + 1) else positional.drop(1)
        if (paths.isNotEmpty()) {
            require(mode == ResetCommand.ResetType.MIXED) { "Path-limited git reset supports the default mixed mode only." }
            val resetPaths = git.reset().setRef(ref)
            paths.forEach(resetPaths::addPath)
            resetPaths.call()
            return ToolResult(true, "Reset index entries to " + ref + ": " + paths.joinToString(", "))
        }
        git.reset().setMode(mode).setRef(ref).call()
        return ToolResult(true, "Reset to " + ref + " (" + mode.name.lowercase() + ").")
    }

    private fun remove(git: Git, args: List<String>): ToolResult {
        val paths = args.filterNot { it.startsWith("-") }
        if (paths.isEmpty()) return ToolResult(false, "Usage: git rm [--cached] <path>", "git_invalid_arguments")
        paths.forEach { git.rm().addFilepattern(it).setCached(args.contains("--cached")).call() }
        return ToolResult(true, "Removed from Git index: " + paths.joinToString(", "))
    }

    private fun tag(git: Git, args: List<String>): ToolResult {
        if (args.isEmpty() || args.first() == "-l" || args.first() == "--list") {
            return ToolResult(true, git.tagList().call().joinToString("\n") { Repository.shortenRefName(it.name) }.ifBlank { "No tags found." })
        }
        if (args.first() == "-d" || args.first() == "--delete") {
            val name = args.getOrNull(1) ?: return ToolResult(false, "Usage: git tag -d <name>", "git_invalid_arguments")
            git.tagDelete().setTags(name).call()
            return ToolResult(true, "Deleted tag '$name'.")
        }
        val tagCommand = git.tag().setName(args.first())
        val messageIndex = args.indexOfFirst { it == "-m" || it == "--message" }
        if (messageIndex >= 0) tagCommand.setMessage(args.getOrNull(messageIndex + 1) ?: "")
        tagCommand.call()
        return ToolResult(true, "Created tag '" + args.first() + "'.")
    }

    private fun revParse(git: Git, args: List<String>): ToolResult {
        val repo = git.repository
        val value = when (args.firstOrNull()) {
            "--show-toplevel" -> repo.workTree?.absolutePath ?: project.absolutePath
            "--show-prefix" -> ""
            "--abbrev-ref" -> {
                val target = args.getOrNull(1) ?: Constants.HEAD
                val full = repo.fullBranch
                if (target == Constants.HEAD && full != null && full.startsWith(Constants.R_HEADS)) {
                    full.removePrefix(Constants.R_HEADS)
                } else if (target == Constants.HEAD) {
                    "HEAD"
                } else {
                    repo.resolve(target)?.let { Repository.shortenRefName(target) }
                        ?: return ToolResult(false, "Unknown Git revision: " + target, "git_revision_missing")
                }
            }
            else -> {
                val ref = args.firstOrNull() ?: Constants.HEAD
                repo.resolve(ref)?.name ?: return ToolResult(false, "Unknown Git revision: " + ref, "git_revision_missing")
            }
        }
        return ToolResult(true, value)
    }

    private fun show(git: Git, args: List<String>): ToolResult {
        val ref = args.firstOrNull() ?: Constants.HEAD
        val id = git.repository.resolve(ref)
            ?: return ToolResult(false, "Unknown Git revision: $ref", "git_revision_missing")
        val commit = git.log().add(id).setMaxCount(1).call().firstOrNull()
            ?: return ToolResult(false, "No commit found for $ref.", "git_revision_missing")
        return ToolResult(true, buildString {
            appendLine("commit ${commit.id.name}")
            appendLine("Author: ${commit.authorIdent.name} <${commit.authorIdent.emailAddress}>")
            appendLine("Date:   ${commit.authorIdent.getWhenAsInstant()}")
            appendLine()
            appendLine(commit.fullMessage.trim())
        }.trim())
    }

    private fun helpText(): String = """
        Oreshnik embedded Git (Eclipse JGit 7.8.1)
        Common commands:
          git init
          git clone <https-url> [directory]
          git status [--short]
          git add <path> | git add -A
          git commit -m "message" [-a]
          git log [--max-count N]
          git branch [-a] | git branch <name> | git branch -d <name>
          git checkout <branch> | git checkout -b <name>
          git switch <branch> | git switch -c <name>
          git diff [--cached]
          git remote [-v] | git remote add <name> <url> | git remote remove <name>
          git fetch [remote] | git pull [remote] | git push [remote]
          git config user.name "Your Name" | git config user.email "you@example.com"
          git reset [--soft|--mixed|--hard] [revision]
          git rm [--cached] <path>
          git tag [-l] | git tag <name> [-m "message"] | git tag -d <name>
          git rev-parse HEAD | git rev-parse --show-toplevel
          git show [revision]
        Remote access currently supports public HTTPS/HTTP remotes; SSH authentication, private-repository credentials and Git LFS are not bundled.
        """.trimIndent()
}
