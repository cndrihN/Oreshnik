package com.cndrih.oreshnik.tools

/** Argument validation and clearer recovery guidance for non-interactive workspace commands. */
internal object WorkspaceCommandArgumentPolicy {
    private val informationalJadxFlags = setOf("--version", "-version", "-v", "--help", "-h", "-?")

    fun isJadxInformationalInvocation(args: List<String>): Boolean =
        args.firstOrNull()?.trim()?.lowercase() in informationalJadxFlags

    fun missingSmaliSubcommand(command: String, args: List<String>): String? {
        val executable = command.trim().lowercase()
        val required = when (executable) {
            "smali" -> "assemble"
            "baksmali" -> "disassemble"
            else -> return null
        }
        val first = args.firstOrNull()?.trim()?.lowercase().orEmpty()
        if (first in setOf(required, "help", "--help", "-h", "--version", "-version")) return null
        return "$executable requires the '$required' subcommand before its options. Usage: $executable $required [options] <input>. For version information, use $executable --version."
    }

    fun grepInformationalOutput(args: List<String>): String? {
        val first = args.firstOrNull()?.trim().orEmpty()
        return when {
            first == "-V" || first.equals("--version", ignoreCase = true) ->
                "Oreshnik built-in grep version 1.0 (project-confined text search)"
            first.equals("-h", ignoreCase = true) || first.equals("--help", ignoreCase = true) ->
                "Usage: grep [-invrRlFE] PATTERN [FILE or DIRECTORY...]\nSupported options: -i ignore case, -n line numbers, -v invert, -r/-R recursive, -l list files, -F fixed string, -E extended regex."
            else -> null
        }
    }
    fun shouldUseHtopForBatchTop(command: String, args: List<String>): Boolean =
        command.equals("top", true) && args.any { it == "-b" || it == "--batch" }

    /**
     * Translate procps top's batch-mode arguments to htop's non-interactive iteration mode.
     * htop does not accept top's -b flag; -n/--max-iterations provides bounded output instead.
     */
    fun htopBatchArguments(args: List<String>): List<String> {
        val translated = args.filterNot { it == "-b" || it == "--batch" }.toMutableList()
        val hasIterationLimit = translated.any { it == "-n" || it == "--max-iterations" }
        if (!hasIterationLimit) translated.addAll(listOf("-n", "1"))
        if (translated.none { it == "-C" || it == "--no-color" }) translated.add(0, "-C")
        return translated
    }

    fun pmapFailureMessage(exitCode: Int, output: String): String? {
        if (output.isNotBlank()) return null
        return "pmap exited with code $exitCode but returned no diagnostic output. The requested PID may have exited or Android may have restricted this process view. Use proc-maps, proc-smaps or proc-status for Oreshnik's supported read-only process metadata."
    }
}
