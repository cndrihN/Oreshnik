package com.cndrih.oreshnik.tools

import java.io.File

/**
 * Prevents common direct-command output flags from writing projects and build artifacts outside
 * Oreshnik's fixed Workspace root. Relative output paths are resolved from the selected project.
 *
 * This is an argument-boundary guard, not an OS sandbox: arbitrary shell/interpreter code still
 * requires the user to run trusted project code and must not be described as fully sandboxed.
 */
internal object WorkspaceCommandOutputPathPolicy {
    fun rejectionReason(
        command: String,
        args: List<String>,
        workspaceRoot: File,
        projectRoot: File
    ): String? {
        val root = workspaceRoot.canonicalFile
        val project = projectRoot.canonicalFile
        if (!isInside(root, project)) return "The selected project folder is outside the fixed Workspace root."

        val destinations = outputDestinations(command.trim().lowercase(), args)
        for (destination in destinations) {
            val candidate = destination.trim().trim('"', '\'')
            if (candidate.isBlank() || candidate == "-" || candidate.startsWith("http://", true) ||
                candidate.startsWith("https://", true) || candidate.startsWith("pipe:")) continue
            val path = File(candidate)
            val resolved = (if (path.isAbsolute) path else File(project, candidate)).canonicalFile
            if (!isInside(root, resolved) && resolved != root) {
                return "Project outputs must stay inside Oreshnik's Workspace root. Rejected destination: " +
                    candidate + ". Use a workspace-relative destination folder."
            }
        }
        return null
    }

    private fun outputDestinations(command: String, args: List<String>): List<String> {
        val values = mutableListOf<String>()
        fun collectOptions(short: Set<String>, long: Set<String>) {
            var index = 0
            while (index < args.size) {
                val arg = args[index]
                when {
                    arg in short || arg in long -> {
                        args.getOrNull(index + 1)?.let(values::add)
                        index += 2
                    }
                    long.any { arg.startsWith(it + "=") } -> {
                        values += arg.substringAfter('=')
                        index++
                    }
                    short.any { arg.startsWith(it) && arg.length > it.length } -> {
                        values += arg.drop(2).removePrefix("=")
                        index++
                    }
                    else -> index++
                }
            }
        }
        when (command) {
            "jadx", "javac", "d8", "r8", "cmake", "ninja", "make" ->
                collectOptions(setOf("-d", "-B", "-C"), setOf("--output-dir", "--build", "--directory"))
            "aapt", "aapt2", "aidl" ->
                collectOptions(setOf("-o"), setOf("--output", "--out"))
            "apktool" ->
                collectOptions(setOf("-o"), setOf("--output", "--output-dir"))
            "unzip" ->
                collectOptions(setOf("-d"), setOf("-d"))
            "tar" -> {
                collectOptions(setOf("-C"), setOf("--directory"))
                collectOptions(setOf("-f"), setOf("--file"))
                args.firstOrNull()?.let { mode ->
                    if ('c' in mode || 'a' in mode) {
                        values += args.drop(1).firstOrNull { !it.startsWith("-") }.orEmpty()
                    }
                }
            }
            "7zz", "7z" -> {
                args.filter { it.startsWith("-o") && it.length > 2 }.forEach { values += it.drop(2) }
                collectOptions(setOf("-o"), emptySet())
            }
            "curl" -> collectOptions(setOf("-o"), setOf("--output"))
            "wget" -> collectOptions(setOf("-O"), setOf("--output-document"))
            "clang", "clang++", "cc", "c++", "ld.lld", "llvm-link" ->
                collectOptions(setOf("-o"), setOf("--output"))
            "zipalign" -> args.lastOrNull()?.let(values::add)
            "apksigner" -> collectOptions(setOf("-o"), setOf("--out", "--output"))
            "npm" -> collectOptions(emptySet(), setOf("--prefix"))
            "pip", "pip3" -> collectOptions(emptySet(), setOf("--target", "--prefix", "--root"))
            "composer" -> collectOptions(emptySet(), setOf("--working-dir", "--working-dir="))
            "cp", "mv", "ln", "install", "rsync" ->
                args.lastOrNull()?.takeIf { it != "--" }?.let(values::add)
            "mkdir", "rmdir", "touch", "rm" -> {
                values += args.filterNot { it.startsWith("-") || it == "--" }
            }
            "zip" -> {
                val positional = args.filterNot { it.startsWith("-") || it == "--" }
                positional.firstOrNull()?.let(values::add)
            }
            "ffmpeg" -> args.lastOrNull()?.let(values::add)
        }

        // CMake install prefixes are output paths even when supplied as a -D definition.
        if (command == "cmake") {
            args.filter { it.startsWith("-DCMAKE_INSTALL_PREFIX=") }
                .forEach { values += it.substringAfter('=') }
        }
        return values.filter { it.isNotBlank() }.distinct()
    }

    private fun isInside(root: File, target: File): Boolean {
        val rootPath = root.canonicalFile.toPath()
        val targetPath = target.canonicalFile.toPath()
        return targetPath == rootPath || targetPath.startsWith(rootPath)
    }
}
