package com.cndrih.oreshnik.tools

/** Argument handling for Oreshnik's project-confined, magic-signature file inspector. */
internal object FileInspectionArguments {
    const val USAGE = "Usage: file <path> [path ...]"

    fun informationalOutput(args: List<String>): String? = when (args.firstOrNull()?.lowercase()) {
        null -> "$USAGE\nThe built-in inspector identifies common file types from magic signatures."
        "-v", "-version", "--version" -> "Oreshnik built-in file inspector version 1.0 (magic-signature mode)"
        "-h", "--help", "-?" -> "$USAGE\nIdentifies common file types without executing or opening them as programs."
        else -> null
    }

    fun unsupportedOptions(args: List<String>): List<String> =
        args.filter { it.startsWith("-") && it != "--" }
            .filterNot { it.lowercase() in setOf("-v", "-version", "--version", "-h", "--help", "-?") }
}
