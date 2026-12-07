package com.cndrih.oreshnik.tools

/** A validated invocation plan for Oreshnik's in-process PHP runtime. */
internal data class EmbeddedPhpCommandPlan(
    val mode: Mode,
    val scriptPath: String? = null,
    val inlineCode: String? = null,
    val scriptArguments: List<String> = emptyList()
) {
    enum class Mode { VERSION, MODULES, INFO, INLINE, FILE }
}

internal sealed interface EmbeddedPhpCommandParseResult {
    data class Ready(val plan: EmbeddedPhpCommandPlan) : EmbeddedPhpCommandParseResult
    data class Rejected(val errorCode: String, val message: String) : EmbeddedPhpCommandParseResult
}

/**
 * Parses the PHP CLI subset supported by the embedded SAPI.
 *
 * Oreshnik owns php.ini and keeps it fixed so extension paths and runtime security settings
 * cannot be overridden by a workspace command. PHP's -c/-d/-n switches therefore return an
 * explicit unsupported-option error instead of being interpreted as script filenames.
 */
internal object EmbeddedPhpCommandParser {
    private const val USAGE =
        "Usage: php [-e] <script.php> [arguments], php -f <script.php> [arguments], " +
            "php -r <code> [arguments], php -v, php -m or php -i"

    fun parse(arguments: List<String>): EmbeddedPhpCommandParseResult {
        if (arguments.isEmpty()) return rejected("php_usage", USAGE)

        var index = 0
        // These CLI flags do not change the script's behavior in this in-process runner.
        while (index < arguments.size && arguments[index] in setOf("-e", "-q")) index++
        if (index >= arguments.size) return rejected("php_usage", USAGE)

        val option = arguments[index]
        return when (option) {
            "-v", "--version" -> ready(EmbeddedPhpCommandPlan(EmbeddedPhpCommandPlan.Mode.VERSION))
            "-m", "--modules" -> ready(EmbeddedPhpCommandPlan(EmbeddedPhpCommandPlan.Mode.MODULES))
            "-i", "--info" -> ready(EmbeddedPhpCommandPlan(EmbeddedPhpCommandPlan.Mode.INFO))
            "-r", "--run" -> {
                if (index + 1 >= arguments.size) rejected("php_usage", "Usage: php -r <code> [arguments]")
                else ready(
                    EmbeddedPhpCommandPlan(
                        mode = EmbeddedPhpCommandPlan.Mode.INLINE,
                        inlineCode = arguments[index + 1],
                        scriptArguments = arguments.drop(index + 2)
                    )
                )
            }
            "-f", "--file" -> {
                if (index + 1 >= arguments.size) rejected("php_usage", "Usage: php -f <script.php> [arguments]")
                else filePlan(arguments[index + 1], arguments.drop(index + 2))
            }
            "--" -> {
                if (index + 1 >= arguments.size) rejected("php_usage", USAGE)
                else filePlan(arguments[index + 1], arguments.drop(index + 2))
            }
            "-S", "--server" -> rejected(
                "php_server_mode_unsupported",
                "PHP's built-in development server is not available in Oreshnik's embedded runtime. Use the static preview server for HTML/CSS/JS projects."
            )
            "-c", "--php-ini" -> configOverrideRejected()
            "-d", "-n" -> configOverrideRejected()
            else -> when {
                option.startsWith("-S") && option.length > 2 -> rejected(
                    "php_server_mode_unsupported",
                    "PHP's built-in development server is not available in Oreshnik's embedded runtime."
                )
                option.startsWith("-c") && option.length > 2 -> configOverrideRejected()
                option.startsWith("-d") && option.length > 2 -> configOverrideRejected()
                option.startsWith("--php-ini=") -> configOverrideRejected()
                option.startsWith("--file=") -> filePlan(option.substringAfter('='), arguments.drop(index + 1))
                option.startsWith("-") -> rejected(
                    "php_option_unsupported",
                    "Unsupported PHP option '$option'. Oreshnik uses its verified bundled php.ini; custom configuration switches are not available. $USAGE"
                )
                else -> filePlan(option, arguments.drop(index + 1))
            }
        }
    }

    private fun filePlan(path: String, scriptArguments: List<String>): EmbeddedPhpCommandParseResult {
        if (path.isBlank()) return rejected("php_usage", "A PHP script path is required. $USAGE")
        return ready(
            EmbeddedPhpCommandPlan(
                mode = EmbeddedPhpCommandPlan.Mode.FILE,
                scriptPath = path,
                scriptArguments = scriptArguments
            )
        )
    }

    private fun configOverrideRejected() = rejected(
        "php_config_override_unsupported",
        "Custom PHP configuration options (-c, --php-ini, -d and -n) are not supported. Oreshnik uses its verified bundled php.ini so extension paths and runtime settings remain consistent."
    )

    private fun ready(plan: EmbeddedPhpCommandPlan) = EmbeddedPhpCommandParseResult.Ready(plan)
    private fun rejected(code: String, message: String) = EmbeddedPhpCommandParseResult.Rejected(code, message)
}
