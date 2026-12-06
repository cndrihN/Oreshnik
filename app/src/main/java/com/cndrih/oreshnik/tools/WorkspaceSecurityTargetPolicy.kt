package com.cndrih.oreshnik.tools

import java.net.URI

/**
 * Best-effort scope validation for direct, top-level scanner invocations.
 *
 * This is deliberately not described as a sandbox: shell commands and embedded code can
 * initiate arbitrary network connections and are outside this argument-level parser.
 */
internal object WorkspaceSecurityTargetPolicy {
    private val targetFlags = mapOf(
        "gobuster" to setOf("-u", "--url"),
        "ffuf" to setOf("-u", "--url"),
        "nuclei" to setOf("-u", "-target", "--target"),
        "httpx" to setOf("-u", "--url", "-target", "--target"),
        "subfinder" to setOf("-d", "--domain"),
        "sqlmap" to setOf("-u", "--url"),
        "dirsearch" to setOf("-u", "--url"),
        "wafw00f" to emptySet(),
        "commix" to setOf("-u", "--url"),
        "xsstrike" to setOf("-u", "--url"),
        "wpscan" to setOf("-u", "--url"),
        "nikto" to setOf("-h", "-host", "--host")
    )

    private val bulkTargetFlags = setOf(
        "-l", "--list", "-list", "--input-list", "-input-file", "--targets", "-targets",
        "-dl", "--domain-list", "-dl"
    )

    private val blockedExploitFlags = setOf(
        "-a", "--all", "--dump", "--dump-all", "--passwords", "--os-shell", "--os-pwn",
        "--os-cmd", "--sql-shell", "--sql-query", "--file-read", "--file-write",
        "--file-dest", "--reg-read", "--reg-add", "--reg-del", "--udf-inject",
        "--priv-esc", "--cleanup", "--dbms-cred", "--password"
    )

    fun isValidSshTargetHost(value: String): Boolean {
        val separator = value.indexOf('@')
        if (separator >= 0 && value.indexOf('@', separator + 1) >= 0) return false
        val username = if (separator >= 0) value.substring(0, separator) else null
        val host = if (separator >= 0) value.substring(separator + 1) else value
        if (username != null && !username.matches(Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,63}"))) return false
        if (host.isBlank() || host.startsWith("-") || host.length > 253) return false
        val labels = host.split('.')
        if (labels.any { !it.matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) }) return false
        if (labels.size == 4 && labels.all { it.all(Char::isDigit) }) {
            return labels.all { it.toIntOrNull()?.let { part -> part in 0..255 } == true }
        }
        return true
    }

    fun authorizedScopes(raw: String): List<String> = raw
        .split(Regex("[,\\s;]+"))
        .mapNotNull(::normalizeScope)
        .distinct()

    private val informationalFlags = setOf(
        "-h", "--help", "-help", "help",
        "-v", "-version", "--version", "version"
    )

    /**
     * Informational scanner invocations do not contact a target and must remain usable
     * before the user configures an authorized target scope.
     *
     * Only an invocation made entirely of explicit help/version tokens is exempt. Any
     * URL/domain/target argument (or any other option) keeps the normal scope gate.
     */
    fun isInformationalInvocation(command: String, args: List<String>): Boolean {
        if (command.lowercase() !in targetFlags || args.isEmpty()) return false
        return args.all { it.trim().lowercase() in informationalFlags }
    }

    fun validate(command: String, args: List<String>, scopes: List<String>): String {
        require(scopes.isNotEmpty()) {
            "Security tools are blocked: configure authorized domains/IPs in Settings > Authorized target scope."
        }

        val normalizedCommand = command.lowercase()
        val flags = targetFlags[normalizedCommand]
            ?: throw IllegalArgumentException("No target-flag policy is defined for $normalizedCommand; this scanner is blocked.")

        val optionNames = args.map { it.substringBefore('=').lowercase() }
        require(optionNames.none { it in bulkTargetFlags }) {
            "Bulk target lists are disabled. Run one explicitly scoped target at a time."
        }

        if (normalizedCommand in setOf("sqlmap", "commix", "xsstrike")) {
            require(optionNames.none { it in blockedExploitFlags }) {
                "Data extraction, command execution, file access and destructive exploitation options are blocked by Oreshnik."
            }
        }

        val targetValues = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val argument = args[index].trim()
            val equalsAt = argument.indexOf('=')
            val option = if (equalsAt > 0) argument.substring(0, equalsAt).lowercase() else argument.lowercase()
            if (option in flags) {
                val value = if (equalsAt > 0) {
                    argument.substring(equalsAt + 1)
                } else {
                    index++
                    args.getOrNull(index).orEmpty()
                }
                require(value.isNotBlank() && !value.startsWith("-")) {
                    "Target option $option requires one URL, domain or IP value."
                }
                targetValues += value
            } else if (normalizedCommand == "wafw00f" &&
                !argument.startsWith("-") &&
                (argument.startsWith("http://", true) || argument.startsWith("https://", true))
            ) {
                // WAFW00F's documented target is positional. Do not treat unrelated bare
                // words, paths, flags or numeric option values as hosts.
                targetValues += argument
            }
            index++
        }

        require(targetValues.size == 1) {
            "Provide exactly one target using this scanner's documented target argument. Bare words and file names are not targets."
        }
        val host = hostFromTarget(targetValues.single())
            ?: throw IllegalArgumentException("The scanner target must be one valid HTTP(S) URL, domain or IPv4 address.")

        require(scopes.any { scope ->
            host == scope || (!isIpv4(scope) && host.endsWith(".$scope"))
        }) {
            "Target $host is outside the user-configured authorized scope: ${scopes.joinToString()}"
        }
        return host
    }

    private fun normalizeScope(value: String): String? {
        var candidate = value.trim().lowercase()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .removePrefix("*.")
            .trimEnd('.')
        if (candidate.startsWith("[") && candidate.endsWith("]")) {
            candidate = candidate.substring(1, candidate.length - 1)
        }
        return candidate.takeIf(::isHostOrIp)
    }

    private fun hostFromTarget(value: String): String? {
        val candidate = value.trim().trim('"', '\'', ',')
        if (candidate.isBlank() || candidate.contains(',') || candidate.startsWith("-")) return null
        val host = if (candidate.startsWith("http://", true) || candidate.startsWith("https://", true)) {
            runCatching {
                val uri = URI(candidate)
                if (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) uri.host else null
            }.getOrNull()
        } else {
            candidate
        }
        return host?.lowercase()?.trimEnd('.')?.takeIf(::isHostOrIp)
    }

    private fun isHostOrIp(value: String): Boolean {
        val host = value.trim().trimEnd('.').lowercase()
        if (host.isBlank() || host.length > 253 || host.startsWith("-") || host.endsWith("-")) return false
        if (isIpv4(host)) return true
        if (host.split('.').size == 4 && host.all { it.isDigit() || it == '.' }) return false
        return host.split('.').all { label ->
            label.isNotBlank() && label.length <= 63 &&
                label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    private fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotBlank() && part.all(Char::isDigit) &&
                part.length <= 3 && part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }
}
