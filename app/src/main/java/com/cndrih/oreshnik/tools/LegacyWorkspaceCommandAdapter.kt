package com.cndrih.oreshnik.tools

/**
 * Compatibility for older models that called workspace_command(action=run) and omitted the
 * executable while sending a conventional grep/ripgrep argument list.
 *
 * This deliberately recognizes only read-only search flags shared by rg and grep. It never
 * guesses build, shell, package-manager, network or mutating commands.
 */
internal object LegacyWorkspaceCommandAdapter {
    private val safeSearchFlags = setOf(
        "-n", "--line-number", "-i", "--ignore-case",
        "-F", "--fixed-strings", "-w", "--word-regexp",
        "-H", "--with-filename", "-h", "--no-filename",
        "-v", "--invert-match", "-l", "--files-with-matches",
        "-L", "--files-without-match", "-c", "--count",
        "-r", "-R", "-E"
    )
    // The app's embedded grep implementation accepts only these short options.
    private val embeddedGrepFlags = setOf("-n", "-i", "-v", "-l", "-F", "-E", "-r", "-R")

    /** ripgrep uses exit code 1 for a successful search with no matches. */
    fun isSuccessfulExit(command: String, exitCode: Int): Boolean =
        exitCode == 0 || (command == "rg" && exitCode == 1)

    fun inferReadOnlySearchCommand(
        args: List<String>,
        availableCommands: Set<String>
    ): String? {
        if (args.isEmpty() || args.first() !in safeSearchFlags) return null

        var searchTermIndex = 0
        while (searchTermIndex < args.size && args[searchTermIndex] in safeSearchFlags) {
            searchTermIndex++
        }
        if (searchTermIndex == 0 || searchTermIndex >= args.lastIndex) return null

        val searchTerm = args[searchTermIndex].trim()
        if (searchTerm.isBlank() || searchTerm.startsWith("-")) return null
        if (args.drop(searchTermIndex + 1).any { it.isBlank() }) return null

        val suppliedFlags = args.take(searchTermIndex)
        return when {
            "rg" in availableCommands -> "rg"
            "grep" in availableCommands && suppliedFlags.all { it in embeddedGrepFlags } -> "grep"
            else -> null
        }
    }
}
