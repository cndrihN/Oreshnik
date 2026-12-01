package com.cndrih.oreshnik.tools

import com.cndrih.oreshnik.AppFileLogger

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Executes project commands without a shell and confines working directories to the app workspace. */
class WorkspaceCommandTool(context: Context, private val workspaceAccess: WorkspaceFolderAccess = WorkspaceFolderAccess(context), private val rootAccessManager: com.cndrih.oreshnik.device.RootAccessManager? = null) : AgentTool {
    private val app = context.applicationContext
    private val workspace = workspaceAccess.root
    private val runtimeRoot = File(app.filesDir, "runtimes").apply { mkdirs() }
    // Keep launcher aliases outside filesDir/runtimes: the root repair recursively fixes that tree.
    // Their symlink targets remain PackageManager-extracted native executables.
    private val runtimeLauncherBin = File(app.cacheDir, "runtime-launcher-bin").apply { mkdirs() }
    private val javaHome = File(runtimeRoot, if (Build.SUPPORTED_ABIS.firstOrNull() == "x86_64") {
        "decompilers/java-21-openjdk-x86_64"
    } else {
        "decompilers/java-21-openjdk"
    })
    private val kotlinHome = File(runtimeRoot, "kotlin/kotlinc")
    private val home = File(app.filesDir, "runtime-home").apply { mkdirs() }
    private val active = AtomicReference<Process?>(null)
    @Volatile var onProgress: ((String) -> Unit)? = null

    override val descriptor = ToolDescriptor(
        id = "workspace_command",
        name = "Project runtimes and network tools",
        description = "Run approved commands in the selected Oreshnik project folder. The command parameter is REQUIRED on every call: for action=run it selects the exact command; for action=capabilities or action=pipeline pass runtime-doctor as an ignored placeholder. This same tool is available to OpenAI-compatible models in Chat and Workspace. Use action=capabilities to discover commands verified on this device and enabled by Settings > Tool categories; action=run for one command or action=pipeline for up to 12 coordinated steps. Use runtime-doctor to inspect permissions, SELinux and mount diagnostics; runtime-smoke-test to test OpenJDK 21 and Kotlin under the ordinary app UID; runtime-repair is an explicit SU-approved repair limited to Oreshnik's private runtime directory and never disables SELinux. Disabled categories are omitted from model command choices and remain blocked at execution. Pipeline roles are run, diagnose, repair and verify. Failed steps can continue only with continue_on_error=true, and an earlier failure is counted as recovered only after a successful final verify step explicitly sets recovers_previous_failures=true. Verify file edits, builds and repairs with an independent tool rather than trusting a completion message. Read-only proc-maps, proc-smaps and proc-status inspect only OS-permitted process metadata; they do not edit memory or inject code. Other bundled runtimes include CPython/pip, Android Node.js/npm, embedded PHP/Composer, Android/Bionic OpenJDK 21, Kotlin CLI 2.4.21, JADX, Apktool, SSH/SFTP/SCP, curl FTP/FTPS, SMB2/3, Radare2, Rizin, Smali/Baksmali and headless security tools when installed. Security assessment is disabled until enabled in Settings and restricted to authorized hosts; one target per run. Project code execution requires explicit permission.",
        permissionLabel = "Execute approved development, build, search and network commands in the selected project folder",
        requiresNetwork = true
    )

    fun cancel() {
        active.get()?.let { p -> p.destroy(); if (p.isAlive) p.destroyForcibly() }
    }

    /** Commands the agent may safely advertise: built-ins/embedded runtimes plus executables verified on this device. */
    private fun hasSecurityToolsAsset(): Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && app.assets.list("")?.contains("security-tools.zip") == true

    private fun isCategoryEnabled(category: String): Boolean =
        app.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
            .getBoolean(category, category != "security_audit")

    private fun isCommandCategoryEnabled(command: String): Boolean =
        categoryForCommand(command)?.let { isCategoryEnabled(it) } ?: true

    fun availableCommands(): List<String> = COMMANDS.filter { command ->
        isCommandCategoryEnabled(command) && when {
            command in PROCESS_INSPECTION_COMMANDS -> true
            command == "runtime-doctor" -> true
            command == "runtime-smoke-test" -> true
            command == "runtime-repair" -> rootAccessManager?.enabled == true
            command == "remote-tool" -> isCategoryEnabled("network") && isCommandRuntimeReady("ssh")
            command in EMBEDDED_PYTHON_COMMANDS -> true
            command == "php" -> isEmbeddedPhpReady()
            command == "composer" -> isEmbeddedPhpReady() && File(runtimeRoot, "composer/composer.phar").isFile
            command in PYTHON_SECURITY_TOOLS -> isHeadlessToolAvailable(command)
            command in HEADLESS_BUNDLE_COMMANDS -> isHeadlessToolAvailable(command)
            command == "grep" || command == "file" -> true
            else -> isCommandRuntimeReady(command)
        }
    }

    fun capabilityReport(): String = buildString {
        appendLine("Available commands on this device:")
        appendLine(availableCommands().joinToString(", ").ifBlank { "No external commands are currently available." })
        appendLine()
        append(runtimeDetails())
        appendLine()
        val headless = listOf("rizin", "frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf", "smali", "baksmali", "dexdump", "sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike").filter { isHeadlessToolAvailable(it) }
        appendLine("Headless reverse engineering/security tools available: " + headless.joinToString().ifBlank { "none" })
        appendLine("Read-only process inspection: " + PROCESS_INSPECTION_COMMANDS.filter { it in availableCommands() }.joinToString().ifBlank { "disabled by category or unavailable" })
        appendLine("Remote bridge: Pwndbg (GDB batch), WPScan, Nikto and Frida client via SSH to a user-managed Linux host.")
        append("Authorized target scope: " + authorizedSecurityTargets().joinToString().ifBlank { "not configured; security tools are blocked" })
    }

    fun runtimeStatus(): String {
        val available = runtimeCommands().filterValues { it != null }.keys.toMutableSet()
        val bundled = mutableListOf("Python 3.13 · bundled", "pip · bundled", "grep · built-in", "file inspection · built-in")
        if (PROCESS_INSPECTION_COMMANDS.all { isCommandCategoryEnabled(it) }) {
            bundled += "proc-maps/proc-smaps/proc-status · built-in read-only handlers"
        }
        if (isCategoryEnabled("network") && isCommandRuntimeReady("ssh")) {
            bundled += "remote-tool · in-app SSH bridge"
        }
        if (File(runtimeRoot, "php/php.ini").isFile) bundled += "PHP 8.4 · embedded"
        if (File(runtimeRoot, "composer/composer.phar").isFile) bundled += "Composer 2.11.3 · bundled"
        if ("node" in available) bundled += "Node.js · bundled"
        if ("npm" in available) bundled += "npm/npx · bundled"
        if ("ssh" in available && "sftp" in available && "scp" in available) bundled += "SSH/SFTP/SCP · bundled"
        if ("curl" in available) bundled += "FTP/FTPS via curl · bundled"
        if ("smb2-ls" in available && "smb2-cp" in available) bundled += "SMB2/3 · bundled"
        if (File(app.applicationInfo.nativeLibraryDir, "libexec_r2.so").canExecute()) bundled += "Radare2 6.2.6 + r2ghidra/r2dec · bundled"
        if (isHeadlessToolAvailable("rizin")) bundled += "Rizin · Android ARM64"
        if (isHeadlessToolAvailable("binsider")) bundled += "Binsider headless static-analysis bridge · Rizin"
        if (isHeadlessToolAvailable("frida-server")) bundled += "Frida server · Android ARM64 (root required)"
        if (isHeadlessToolAvailable("smali") && isHeadlessToolAvailable("baksmali")) bundled += "Smali/Baksmali · Java CLI"
        val goTools = listOf("nuclei", "httpx", "subfinder", "gobuster", "ffuf").filter { isHeadlessToolAvailable(it) }
        if (goTools.isNotEmpty()) bundled += "Go security/recon · " + goTools.joinToString(", ")
        val pythonTools = listOf("sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike").filter { isHeadlessToolAvailable(it) }
        if (pythonTools.isNotEmpty()) bundled += "Python security tools · " + pythonTools.joinToString(", ")
        if (isJavaRuntimeVerified()) bundled += "OpenJDK 21 · Android/Bionic (smoke-tested)"
        if (resolve("kotlinc") != null && resolve("kotlin") != null) bundled += "Kotlin CLI 2.4.21 · OpenJDK-backed compiler and runner"
        if ("jadx" in available && "apktool" in available) bundled += "JADX 1.5.7 + Apktool 3.0.3 · Java CLI ready"
        val extras = listOf("7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "aapt2", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool").filter { it in available }
        if (extras.isNotEmpty()) bundled += "Bionic CLI · " + extras.joinToString(", ")
        return bundled.distinct().joinToString(" · ")
    }

    fun runtimeDetails(): String = COMMANDS.joinToString("\n") { command ->
        command + ": " + runtimeCommandDetail(command)
    } + "\nPython: bundled CPython 3.13 (Chaquopy)" +
        "\nRadare2: " + (if (File(app.applicationInfo.nativeLibraryDir, "libexec_r2.so").canExecute()) "6.2.6 with r2ghidra/r2dec plugins" else "not installed") +
        "\nRizin: " + (if (isHeadlessToolAvailable("rizin")) "Android ARM64 portable CLI" else "not installed") +
        "\nFrida: " + (if (isHeadlessToolAvailable("frida-server")) "Android ARM64 server bundled; root required; local Frida client not bundled" else "not installed") +
        "\nSmali/Baksmali: " + (if (isHeadlessToolAvailable("smali") && isHeadlessToolAvailable("baksmali")) "3.0.10 headless Java CLI" else "not installed") +
        "\nGo scanners: " + listOf("nuclei", "httpx", "subfinder", "gobuster", "ffuf").filter { isHeadlessToolAvailable(it) }.joinToString(", ") +
        "\nPython scanners: " + listOf("sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike").filter { isHeadlessToolAvailable(it) }.joinToString(", ") +
        "\nSecurity target scope: " + authorizedSecurityTargets().joinToString(", ").ifBlank { "not configured" } +
        "\nJava: " + (if (resolve("java") != null) "OpenJDK 21 Android/Bionic launcher in nativeLibraryDir" else "not ready; see java launcher diagnostics above") +
        "\nKotlin CLI: " + (if (resolve("kotlinc") != null && resolve("kotlin") != null) "2.4.21 compiler and runner (OpenJDK-backed)" else "not ready; requires Kotlin compiler files and the executable OpenJDK launcher") +
        "\nJADX/Apktool: " + (if (resolve("jadx") != null && resolve("apktool") != null) "JADX 1.5.7 CLI + Apktool 3.0.3 CLI ready" else "not installed or Java launcher unavailable") +
        "\nOptional ARM64 tools verified: " + File(runtimeRoot, "network/available-tools.txt").takeIf { it.isFile }?.readText()?.trim().orEmpty().ifBlank { "none" } +
        "\nOptional ARM64 tools skipped: " + File(runtimeRoot, "network/skipped-tools.txt").takeIf { it.isFile }?.readText()?.trim().orEmpty().ifBlank { "none" } +
        "\nFile inspection: built-in (magic signatures; project-confined paths)" +
        "\nPHP: " + (if (File(runtimeRoot, "php/php.ini").isFile) "embedded PHP 8.4 (Android API 28+)" else "not bundled") +
        "\nComposer: " + (if (File(runtimeRoot, "composer/composer.phar").isFile) "bundled Composer 2.11.3 PHAR" else "not bundled") +
        "\nNode.js/npm: " + (if (File(app.applicationInfo.nativeLibraryDir, "libnode_exec.so").isFile) "Node.js 26.13.1 for Android ARM by Towartz (ARM64; APK-extracted)" else "not bundled for this ABI") +
        "\nSSH/SFTP/SCP: " + (if (File(runtimeRoot, "network/bin/ssh").isFile && resolve("ssh") != null) "OpenSSH Android client binaries" else "not bundled") +
        "\nFTP/FTPS: " + (if (File(runtimeRoot, "network/bin/curl").isFile && resolve("curl") != null) "curl FTP/FTPS client (use ftp:// or ftps:// URLs)" else "not bundled") +
        "\nSMB2/3: " + (if (File(runtimeRoot, "network/bin/smb2-ls").isFile && File(runtimeRoot, "network/bin/smb2-cp").isFile) "libsmb2 CLI (smb2-ls/smb2-cp)" else "not bundled") +
        "\nAdditional Bionic utilities: " + listOf("7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "aapt2", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool").filter { File(app.applicationInfo.nativeLibraryDir, "libexec_net_" + it + ".so").canExecute() }.joinToString(", ") +
        "\nThird-party runtime credits: Towartz (GPL-3.0 with additional terms), OpenSSH (BSD-style), curl (curl license), libsmb2 (LGPL-2.1; smb2-cp GPL-3.0), npm CLI (Artistic-2.0), PHPAndro (BSD-2-Clause), Composer (MIT)" +
        "\nApp runtime data folder: " + runtimeRoot.absolutePath +
        "\nNative executable folder: " + app.applicationInfo.nativeLibraryDir

    private fun runtimeCommandDetail(command: String): String = when {
        command == "remote-tool" -> if (isCommandRuntimeReady("ssh")) "in-app SSH bridge; uses " + resolve("ssh")!!.absolutePath + " (network category)"
            else "in-app SSH bridge; SSH runtime files are not installed for this ABI"
        command == "proc-maps" -> "built-in read-only /proc/<pid>/maps inspection"
        command == "proc-smaps" -> "built-in read-only /proc/<pid>/smaps_rollup inspection"
        command == "proc-status" -> "built-in read-only /proc/<pid>/status inspection"
        command == "grep" -> "built-in project text search"
        command == "file" -> "built-in file signature inspection"
        command == "php" -> if (isEmbeddedPhpReady()) "embedded PHP 8.4 through PhpRunner; no filesDir executable is launched" else "embedded PHP runtime data is not installed"
        command == "composer" -> if (isEmbeddedPhpReady() && File(runtimeRoot, "composer/composer.phar").isFile) "Composer PHAR through embedded PHP 8.4; no filesDir executable is launched" else "Composer PHAR or embedded PHP runtime is not installed"
        command in JAVA_LAUNCHER_COMMANDS -> {
            val launcher = javaLauncherFile()
            val resolved = resolve(command)
            when {
                resolved != null -> "OpenJDK-backed command wrapper via " + launcher.absolutePath
                !launcher.isFile -> "OpenJDK launcher missing from APK native libraries: " + launcher.absolutePath
                !launcher.canExecute() -> "OpenJDK launcher lacks executable permission: " + launcher.absolutePath + "; it must be APK-extracted, not launched from filesDir"
                !isJavaRuntimeVerified() -> "OpenJDK launcher is present, but the on-device Java 21 smoke test has not passed for this installed runtime bundle"
                command in setOf("kotlinc", "kotlin") && !File(kotlinHome, "lib/kotlin-compiler.jar").isFile ->
                    "Kotlin compiler distribution is not installed: " + kotlinHome.absolutePath
                else -> "Java runtime or required tool files are not ready; launcher=" + launcher.absolutePath
            }
        }
        else -> if (isCommandRuntimeReady(command)) resolve(command)!!.absolutePath else "not installed for this device ABI"
    }

    /**
     * Child processes may spawn sibling tools by command name. Provide aliases whose target
     * inode is the PackageManager-extracted executable, never a copied ELF under app_data_file.
     */
    private fun ensureNativeLauncherAliases() {
        runtimeLauncherBin.mkdirs()
        val native = File(app.applicationInfo.nativeLibraryDir)
        val aliases = linkedMapOf<String, String>()
        aliases["java"] = "libjava_exec.so"
        aliases["node"] = "libnode_exec.so"
        aliases["r2"] = "libexec_r2.so"
        aliases["radare2"] = "libexec_r2.so"
        listOf("rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider")
            .forEach { aliases[it] = "libexec_sec_rizin.so" }
        listOf("frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf")
            .forEach { aliases[it] = "libexec_sec_$it.so" }
        aliases["curl"] = "libexec_net_curl.so"
        aliases["ftp"] = "libexec_net_curl.so"
        listOf("ssh", "sftp", "scp", "smb2-ls", "smb2-cp")
            .forEach { aliases[it] = "libexec_net_$it.so" }
        listOf("7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim",
            "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "file", "fd", "xxd", "ncat", "socat",
            "bvi", "bmore", "aapt2", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza",
            "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps",
            "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool")
            .forEach { aliases[it] = "libexec_net_$it.so" }

        aliases.forEach { (alias, nativeName) ->
            val target = File(native, nativeName)
            if (!target.isFile || !target.canExecute()) return@forEach
            val link = File(runtimeLauncherBin, alias)
            val alreadyCorrect = runCatching { link.canonicalFile == target.canonicalFile }.getOrDefault(false)
            if (alreadyCorrect) return@forEach
            if (link.exists() || runCatching { android.system.Os.readlink(link.absolutePath) }.isSuccess) {
                runCatching { java.nio.file.Files.deleteIfExists(link.toPath()) }
            }
            runCatching { android.system.Os.symlink(target.absolutePath, link.absolutePath) }
                .onFailure {
                    AppFileLogger.warn("RuntimeLauncher", "Could not create native launcher alias for $alias", it)
                }
        }
    }

    private fun javaLauncherFile(): File =
        File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so")

    /**
     * Executes the exact OpenJDK launcher used by normal workspace tools, under the app UID.
     * It deliberately does not retry as root: that would hide app-domain SELinux/noexec failures.
     */
    private fun runRuntimeSmokeTest(): ToolResult {
        val launcher = javaLauncherFile()
        val compilerJar = File(kotlinHome, "lib/kotlin-compiler.jar")
        if (!launcher.isFile || !launcher.canExecute()) {
            return ToolResult(
                false,
                "OpenJDK launcher is missing or not executable: ${launcher.absolutePath}. " +
                    "Run runtime-doctor to inspect its mount, owner, mode and SELinux labels.",
                "java_launcher_unavailable"
            )
        }
        if (!compilerJar.isFile) {
            return ToolResult(
                false,
                "Kotlin compiler payload is missing: ${compilerJar.absolutePath}. " +
                    "The Kotlin bundle was not extracted; run runtime-doctor and retry.",
                "kotlin_compiler_missing"
            )
        }

        val testRoot = File(app.cacheDir, "oreshnik-runtime-smoke-" + UUID.randomUUID())
        val classes = File(testRoot, "classes")
        if (!testRoot.mkdirs() || !classes.mkdirs()) {
            return ToolResult(false, "Could not create private runtime smoke-test workspace.", "smoke_workspace_failed")
        }
        val output = StringBuilder()
        var passed = true
        fun runNative(command: String, args: List<String>, timeoutMs: Long = 15000): Boolean {
            val executable = resolve(command) ?: return true
            if (!isCommandRuntimeReady(command)) return true
            val log = File(testRoot, "native-" + command + ".log")
            return try {
                val process = ProcessBuilder(listOf(executable.absolutePath) + args)
                    .directory(testRoot)
                    .redirectErrorStream(true)
                    .redirectOutput(log)
                    .apply {
                        environment()["HOME"] = home.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["PATH"] = listOf(
                            runtimeLauncherBin.path,
                            app.applicationInfo.nativeLibraryDir,
                            "/system/bin",
                            "/system/xbin",
                            System.getenv("PATH").orEmpty()
                        ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
                        environment()["LD_LIBRARY_PATH"] = listOf(
                            app.applicationInfo.nativeLibraryDir,
                            File(runtimeRoot, "network/lib").path,
                            File(runtimeRoot, "lib").path,
                            File(runtimeRoot, "lib64").path,
                            File(runtimeRoot, "security-tools/rizin/lib").path,
                            File(runtimeRoot, "security-tools/rizin/lib64").path,
                            System.getenv("LD_LIBRARY_PATH").orEmpty()
                        ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
                        environment()["TERM"] = "dumb"
                    }
                    .start()
                if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    output.appendLine("$command native launcher: TIMEOUT")
                    output.appendLine(log.takeIf { it.isFile }?.readText()?.takeLast(2000).orEmpty())
                    return false
                }
                val text = log.takeIf { it.isFile }?.readText()?.takeLast(4000).orEmpty()
                val ok = process.exitValue() == 0
                output.appendLine("$command native launcher: " + if (ok) "PASS (${executable.absolutePath})" else "FAIL (exit ${process.exitValue()})")
                if (text.isNotBlank()) output.appendLine(text.trim())
                ok
            } catch (error: Exception) {
                output.appendLine("$command native launcher: FAIL (${error.javaClass.simpleName}: ${error.message})")
                false
            } finally {
                log.delete()
            }
        }

        fun run(
            label: String,
            args: List<String>,
            timeoutMs: Long,
            executable: File = launcher
        ): Boolean {
            val log = File(testRoot, label.lowercase().replace(Regex("[^a-z0-9]+"), "-") + ".log")
            return try {
                val process = ProcessBuilder(listOf(executable.absolutePath) + args)
                    .directory(testRoot)
                    .redirectErrorStream(true)
                    .redirectOutput(log)
                    .apply {
                        environment()["HOME"] = home.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["JAVA_TOOL_OPTIONS"] =
                            "-Djava.awt.headless=true -Duser.home=${home.absolutePath} -Djava.io.tmpdir=${app.cacheDir.absolutePath}"
                        environment()["LD_LIBRARY_PATH"] = listOf(
                            app.applicationInfo.nativeLibraryDir,
                            javaHome.resolve("lib").path,
                            javaHome.resolve("lib/server").path,
                            javaHome.resolve("lib/jli").path,
                            System.getenv("LD_LIBRARY_PATH").orEmpty()
                        ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
                    }
                    .start()
                if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    output.appendLine("$label: TIMEOUT after ${timeoutMs}ms")
                    output.appendLine(log.takeIf { it.isFile }?.readText()?.takeLast(4000).orEmpty())
                    return false
                }
                val text = log.takeIf { it.isFile }?.readText()?.takeLast(8000).orEmpty()
                val ok = process.exitValue() == 0
                output.appendLine("$label: " + if (ok) "PASS" else "FAIL (exit ${process.exitValue()})")
                if (text.isNotBlank()) output.appendLine(text.trim())
                ok
            } catch (error: Exception) {
                output.appendLine("$label: FAIL (${error.javaClass.simpleName}: ${error.message})")
                false
            } finally {
                log.delete()
            }
        }

        return try {
            output.appendLine("Execution identity: app UID ${android.os.Process.myUid()}, not root")
            output.appendLine("SELinux mode is unchanged; no SU fallback is used.")
            val javaCommandOk = run("OpenJDK 21 -version", listOf("-version"), 25000)
            val javaOk = javaCommandOk && output.contains("version \"21")
            if (javaCommandOk && !javaOk) {
                output.appendLine("OpenJDK version check failed: launcher exited successfully but did not report version 21.")
            }
            passed = javaOk && passed
            if (javaOk) {
                val source = File(testRoot, "RuntimeSmoke.kt")
                source.writeText("fun main() { println(\"ORESHNIK_KOTLIN_SMOKE_OK\") }")
                val compilerArgs = listOf(
                    "-Djava.awt.headless=true", "-Xmx768m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(kotlinHome, "lib/*").absolutePath,
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    source.absolutePath, "-d", classes.absolutePath
                )
                val compileOk = run("Kotlin CLI compile", compilerArgs, 120000)
                passed = compileOk && passed
                if (compileOk) {
                    val classPath = classes.absolutePath + File.pathSeparator +
                        File(kotlinHome, "lib/*").absolutePath
                    val runOk = run(
                        "Kotlin program execution",
                        listOf("-Djava.awt.headless=true", "-Xmx512m", "-cp", classPath, "RuntimeSmokeKt"),
                        30000
                    )
                    val marker = output.contains("ORESHNIK_KOTLIN_SMOKE_OK")
                    // The marker is emitted by the executed Kotlin program and is visible in the
                    // per-step output accumulated by run(); inspect the execution log result too.
                    passed = runOk && marker && passed
                }
            }
            ensureNativeLauncherAliases()
            val javaAlias = File(runtimeLauncherBin, "java")
            if (javaAlias.isFile) {
                val aliasOk = run("OpenJDK 21 through PATH alias", listOf("-version"), 25000, javaAlias)
                passed = aliasOk && passed
            } else {
                output.appendLine("OpenJDK PATH alias: FAIL (native launcher alias was not created)")
                passed = false
            }

            // Also test representative non-JVM executables from nativeLibraryDir. These
            // are skipped when the user has not installed/enabled that optional runtime.
            val nativeChecks = listOf(
                "node" to listOf("--version"),
                "curl" to listOf("--version"),
                "ssh" to listOf("-V"),
                "rizin" to listOf("-v"),
                "r2" to listOf("-v"),
                "sqlite3" to listOf("--version")
            )
            nativeChecks.forEach { (command, args) ->
                if (isCommandCategoryEnabled(command) && isCommandRuntimeReady(command)) {
                    val ok = runNative(command, args)
                    passed = ok && passed
                } else {
                    output.appendLine("$command native launcher: SKIP (not installed or its Settings category is disabled)")
                }
            }

            output.appendLine()
            output.appendLine(if (passed) "RESULT: OpenJDK 21, Kotlin compile/run, and every reported optional native launcher test passed under the ordinary app UID."
                else "RESULT: Runtime smoke test failed. Run runtime-doctor; do not switch SELinux to permissive or execute the test as root.")
            output.appendLine("Launcher: " + launcher.absolutePath)
            output.appendLine("Kotlin home: " + kotlinHome.absolutePath)
            ToolResult(passed, output.toString(), if (passed) null else "runtime_smoke_test_failed")
        } finally {
            testRoot.deleteRecursively()
        }
    }

    private fun isJavaRuntimeVerified(): Boolean {
        val expectedManifest = runCatching {
            app.assets.open("decompilers/manifest.txt").bufferedReader().use { it.readText().trim() }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return false
        val marker = File(runtimeRoot, ".decompilers-installed")
        return marker.isFile && runCatching { marker.readText() == expectedManifest }.getOrDefault(false) &&
            javaLauncherFile().isFile && javaLauncherFile().canExecute()
    }
    override suspend fun execute(request: ToolRequest): ToolResult = withContext(Dispatchers.IO) {
        var process: Process? = null
        var log: File? = null
        try {
            workspaceAccess.syncFromSelected()
            val action = request.arguments["action"].orEmpty().ifBlank { "run" }
            if (action == "capabilities") {
                // A capability query must be cheap, deterministic and bootstrap-free.
                // Installation is explicit or performed per-command by installRuntimeForCommand().
                return@withContext ToolResult(true, capabilityReport())
            }
            if (action == "pipeline") return@withContext executePipeline(request)
            require(action == "run") { "Supported actions: capabilities, run, pipeline" }
            val command = request.arguments["command"].orEmpty().trim().lowercase()
            require(command.isNotBlank()) {
                "Missing required command parameter. For action=run, provide one command from availableCommands. For action=capabilities or action=pipeline, provide runtime-doctor as the required placeholder (it is ignored by those actions)."
            }
            require(command in COMMANDS) { "Unsupported command. Allowed: " + COMMANDS.joinToString() }
            val category = categoryForCommand(command)
            require(category == null || app.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
                .getBoolean(category, category != "security_audit")) {
                "The " + category + " tool category is disabled. Enable it in Settings > Tool categories."
            }
            val relative = request.arguments["project"].orEmpty().trim()
            val root = workspace.canonicalFile
            val project = if (relative.isBlank() || relative == ".") root else File(root, relative).canonicalFile
            require(project.path == root.path || project.path.startsWith(root.path + File.separator)) { "Project path escapes the private workspace" }
            require(project.isDirectory) { "Project directory does not exist: " + relative }

            val runtimeInstaller = WorkspaceRuntimeInstaller(app)
            if (command in JAVA_LAUNCHER_COMMANDS) {
                val installFailure = runCatching { runtimeInstaller.installJavaRuntime(command) }.exceptionOrNull()
                if (installFailure != null) {
                    AppFileLogger.error("JavaRuntimeInstaller", "Java-backed command setup failed for $command", installFailure)
                    return@withContext ToolResult(
                        false,
                        "The OpenJDK runtime could not be prepared for $command. Java-backed commands now install only their own required runtime bundle, independently of Node, PHP, SSH and other optional tools.\n" +
                            "Launcher: " + javaLauncherFile().absolutePath + "\n" +
                            "Installer: " + (installFailure.message ?: installFailure.javaClass.simpleName) + "\n\n" +
                            runtimeDetails(),
                        "java_runtime_install_failed"
                    )
                }
            } else if (command in BUNDLED_RUNTIME_COMMANDS && !isCommandRuntimeReady(command)) {
                val installFailure = runCatching { runtimeInstaller.installRuntimeForCommand(command) }.exceptionOrNull()
                if (installFailure != null && !isCommandRuntimeReady(command)) {
                    AppFileLogger.error("RuntimeInstaller", "Independent $command runtime setup failed", installFailure)
                    return@withContext ToolResult(
                        false,
                        "The $command runtime could not be installed independently. Other runtime families were not invoked.\n" +
                            (installFailure.message ?: installFailure.javaClass.simpleName) + "\n\n" + runtimeDetails(),
                        "runtime_install_failed"
                    )
                }
            }
            val rawArgs = request.arguments["args"].orEmpty()
            val args = if (rawArgs.isBlank()) {
                emptyList()
            } else if (rawArgs.trimStart().startsWith("[")) {
                val array = JSONArray(rawArgs)
                (0 until array.length()).map { index ->
                    when (val value = array.opt(index)) {
                        null, JSONObject.NULL -> ""
                        is String -> value
                        else -> value.toString()
                    }
                }
            } else {
                // Compatibility for existing OpenAI-compatible callers that sent args as a string.
                rawArgs.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            }
            val timeout = request.arguments["timeout_seconds"]?.toLongOrNull()?.coerceIn(1, 600) ?: 300L
            if (command == "runtime-smoke-test") {
                require(args.isEmpty()) { "Usage: runtime-smoke-test" }
                val installFailure = runCatching { runtimeInstaller.installJavaRuntime("kotlinc") }.exceptionOrNull()
                if (installFailure != null) {
                    return@withContext ToolResult(
                        false,
                        "Runtime installation could not reach the Java/Kotlin smoke tests.\n" +
                            (installFailure.message ?: installFailure.javaClass.simpleName) + "\n\n" +
                            "Kotlin payloads are extracted before the OpenJDK launch check, so a launcher failure does not discard the compiler bundle.\n\n" +
                            runtimeDetails(),
                        "runtime_install_failed"
                    )
                }
                return@withContext runRuntimeSmokeTest()
            }
            if (command == "runtime-doctor") {
                require(args.isEmpty()) { "Usage: runtime-doctor" }
                val basic = buildString {
                    appendLine("Oreshnik runtime diagnostics")
                    appendLine("App UID/GID: ${android.os.Process.myUid()}/${android.system.Os.getegid()}")
                    appendLine("Runtime directory: ${runtimeRoot.absolutePath}")
                    appendLine("Runtime directory readable/writable/executable: ${runtimeRoot.canRead()}/${runtimeRoot.canWrite()}/${runtimeRoot.canExecute()}")
                    appendLine("Native library directory: ${app.applicationInfo.nativeLibraryDir}")
                    appendLine("Native library directory readable/executable: ${File(app.applicationInfo.nativeLibraryDir).canRead()}/${File(app.applicationInfo.nativeLibraryDir).canExecute()}")
                    appendLine("OpenJDK executable entrypoint: ${javaLauncherFile().absolutePath}")
                    appendLine("JRE bin/java under filesDir is runtime data only and is never executed directly.")
                    appendLine("SELinux app_data_file entrypoint access is not assumed; native ELF launchers must be APK-extracted into nativeLibraryDir.")
                    appendLine("SELinux (app-visible): " + runCatching { File("/sys/fs/selinux/enforce").readText().trim() }.getOrDefault("not readable"))
                    appendLine("Mounts containing noexec: " + runCatching { File("/proc/mounts").readLines().filter { it.contains("noexec") }.take(20).joinToString("\n") }.getOrDefault("not readable"))
                    appendLine()
                    append(runtimeDetails())
                }
                val rootReport = if (rootAccessManager?.enabled == true) {
                    runCatching {
                        rootAccessManager.inspectRuntimeDirectory(
                            runtimeRoot,
                            File(app.applicationInfo.nativeLibraryDir),
                            android.os.Process.myPid()
                        )
                    }
                        .fold({ "\nRoot/SELinux/mount diagnostics:\n" + it }, { "\nRoot diagnostics failed: " + (it.message ?: it.javaClass.simpleName) })
                } else "\nRoot diagnostics: disabled (ordinary app diagnostics only)"
                return@withContext ToolResult(true, basic + rootReport)
            }
            if (command == "runtime-repair") {
                require(args.isEmpty()) { "Usage: runtime-repair (repairs only Oreshnik's private runtimes directory)" }
                val manager = rootAccessManager
                    ?: return@withContext ToolResult(false, "Root access manager is unavailable.", "root_unavailable")
                require(manager.enabled) { "Enable Device Root (SU) in Oreshnik settings before requesting runtime-repair." }
                val result = manager.repairRuntimeDirectory(runtimeRoot, android.os.Process.myUid(), android.system.Os.getegid())
                return@withContext ToolResult(
                    true,
                    result + "\nRe-run runtime-doctor and retry the affected command. " +
                        "This repairs ownership/data permissions only; it cannot grant SELinux app_data_file entrypoint permission or bypass a noexec mount. Native ELF programs must still launch from APK-extracted nativeLibraryDir."
                )
            }
            if (command in PROCESS_INSPECTION_COMMANDS) {
                return@withContext runProcessInspection(command, args)
            }
            if (command == "remote-tool") {
                return@withContext executeRemoteTool(project, args, timeout)
            }
            if (command == "grep") return@withContext runEmbeddedGrep(project, args)
            if (command == "file") return@withContext runFileInspection(project, args)
            if (command == "frida-server") {
                val manager = rootAccessManager
                    ?: return@withContext ToolResult(false, "Root access manager is unavailable.", "root_unavailable")
                val server = File(app.applicationInfo.nativeLibraryDir, "libexec_sec_frida-server.so").canonicalPath
                require(File(server).isFile && File(server).canExecute()) {
                    "Frida server executable is not installed in Android's extracted native library directory."
                }
                val quoted = "'" + server.replace("'", "'\\''") + "'"
                val output = manager.executeCancellable("chmod 755 $quoted && ($quoted >/dev/null 2>&1 </dev/null & echo $!)")
                AppFileLogger.info("Frida", "Started Android ARM64 Frida server through enabled root access")
                return@withContext ToolResult(true, "Frida server launch requested through SU. Process output: $output")
            }
            if (command == "binsider") {
                require(args.size == 1) { "Usage: binsider <binary-file-inside-selected-project>" }
                val target = File(project, args.single()).canonicalFile
                require(target.isFile && target.path.startsWith(project.canonicalPath + File.separator)) {
                    "Binsider analysis accepts one existing file inside the selected project folder."
                }
            }
            if (command in PYTHON_SECURITY_TOOLS) {
                validateAuthorizedSecurityTarget(command, args)
                val result = runBundledPythonTool(command, project, args, timeout)
                workspaceAccess.syncToSelected()
                return@withContext result
            }
            if (command in SECURITY_NETWORK_TOOLS) validateAuthorizedSecurityTarget(command, args)
            if (command in EMBEDDED_PYTHON_COMMANDS) {
                val result = runEmbeddedPython(command, project, args, timeout)
                workspaceAccess.syncToSelected()
                return@withContext result
            }
            if (command == "php" || command == "composer") {
                val result = runEmbeddedPhp(command, project, args)
                workspaceAccess.syncToSelected()
                return@withContext result
            }
            val javaExecutable = javaLauncherFile()
            val executable = if (command in JAVA_LAUNCHER_COMMANDS) {
                javaExecutable.takeIf { it.isFile && it.canExecute() }
            } else resolve(command)?.takeIf { isCommandRuntimeReady(command) }
            executable ?: return@withContext ToolResult(
                false,
                command + " is not bundled for this device or is unavailable.\n\n" + runtimeDetails(),
                "runtime_missing"
            )
            val commandArgs = when (command) {
                "kotlinc" -> listOf("-Djava.awt.headless=true", "-Xmx1536m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(kotlinHome, "lib/*").absolutePath,
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler") + args
                "kotlin" -> listOf("-Djava.awt.headless=true", "-Xmx1024m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(kotlinHome, "lib/*").absolutePath,
                    "org.jetbrains.kotlin.runner.Main") + args
                "npm" -> listOf(File(runtimeRoot, "node/lib/node_modules/npm/bin/npm-cli.js").absolutePath) + args
                "npx" -> listOf(File(runtimeRoot, "node/lib/node_modules/npm/bin/npx-cli.js").absolutePath) + args
                "jadx" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(runtimeRoot, "decompilers/jadx/lib/*").absolutePath,
                    "jadx.cli.JadxCLI") + args
                "apktool" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-jar", File(runtimeRoot, "decompilers/apktool/apktool_3.0.3.jar").absolutePath) + args
                "smali" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-jar", File(runtimeRoot, "security-tools/reverse/smali.jar").absolutePath) + args
                "baksmali" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-jar", File(runtimeRoot, "security-tools/reverse/baksmali.jar").absolutePath) + args
                "dexdump" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-jar", File(runtimeRoot, "security-tools/reverse/baksmali.jar").absolutePath, "dump") + args
                "binsider" -> listOf("-q", "-c", "iI; iS; iE; izz") + args
                else -> args
            }
            log = File(app.cacheDir, "workspace-command-" + UUID.randomUUID() + ".log")
            ensureNativeLauncherAliases()
            val path = listOf(
                runtimeLauncherBin.path,
                app.applicationInfo.nativeLibraryDir,
                "/system/bin",
                "/system/xbin",
                System.getenv("PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            process = ProcessBuilder(listOf(executable.absolutePath) + commandArgs)
                .directory(project).redirectErrorStream(true).redirectOutput(log)
                .apply {
                    environment()["HOME"] = if (command == "r2" || command == "radare2") File(app.filesDir, "radare2/bin").absolutePath else home.absolutePath
                    environment()["TMPDIR"] = app.cacheDir.absolutePath
                    environment()["PATH"] = path
                    if (command in JAVA_LAUNCHER_COMMANDS) {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["JAVA_TOOL_OPTIONS"] = "-Djava.awt.headless=true -Duser.home=${home.absolutePath} -Djava.io.tmpdir=${app.cacheDir.absolutePath}"
                    }
                    if (command in setOf("rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider")) {
                        environment()["RZ_PREFIX"] = File(runtimeRoot, "security-tools/rizin").absolutePath
                    }
                    environment()["LD_LIBRARY_PATH"] = listOf(
                        app.applicationInfo.nativeLibraryDir,
                        javaHome.resolve("lib").path, javaHome.resolve("lib/server").path, javaHome.resolve("lib/jli").path,
                        File(runtimeRoot, "lib").path, File(runtimeRoot, "lib64").path, File(runtimeRoot, "network/lib").path, File(runtimeRoot, "security-tools/rizin/lib").path, File(runtimeRoot, "security-tools/rizin/lib64").path,
                        File(app.filesDir, "radare2/lib").path, File(app.filesDir, "libs").path,
                        System.getenv("LD_LIBRARY_PATH").orEmpty()
                    ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
                    environment()["COMPOSER_HOME"] = File(home, ".composer").apply { mkdirs() }.absolutePath
                    environment()["npm_config_cache"] = File(home, ".npm").apply { mkdirs() }.absolutePath
                    environment()["npm_config_nodedir"] = File(runtimeRoot, "node").absolutePath
                    if (command == "r2" || command == "radare2") {
                        environment()["R2_PREFIX"] = File(app.filesDir, "radare2").absolutePath
                        environment()["R2_LIBR_PLUGINS"] = File(app.filesDir, "r2work/radare2/plugins").absolutePath
                        environment()["R2_LIBDIR"] = File(app.filesDir, "radare2/lib").absolutePath
                        environment()["R2_DATDIR"] = File(app.filesDir, "r2work/radare2").absolutePath
                    }
                    environment()["PYTHONNOUSERSITE"] = "1"
                    environment()["TERM"] = "dumb"
                    request.arguments["input_file"]?.takeIf { it.isNotBlank() }?.let { environment()["ORESHNIK_PREVIOUS_OUTPUT_FILE"] = it }
                }.start()
            active.set(process)
            var reported = 0L
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout)
            while (process.isAlive && System.nanoTime() < deadline) {
                delay(350)
                val size = log.length()
                if (size > reported) {
                    val content = log.readText(Charsets.UTF_8)
                    val start = reported.coerceAtMost(content.length.toLong()).toInt()
                    val chunk = content.substring(start)
                    if (chunk.isNotBlank()) onProgress?.invoke(chunk.takeLast(3500))
                    reported = size
                }
            }
            val timedOut = process.isAlive
            if (timedOut) cancel()
            val output = if (log.exists()) log.readText(Charsets.UTF_8).takeLast(MAX_OUTPUT) else "(no output)"
            workspaceAccess.syncToSelected()
            if (timedOut) {
                AppFileLogger.error("WorkspaceCommand", "$command timed out after $timeout seconds")
                ToolResult(false, command + " timed out after " + timeout + "s and was stopped.\n\n" + output, "command_timeout")
            } else {
                val code = process.exitValue()
                if (code != 0) AppFileLogger.warn("WorkspaceCommand", "$command exited with code $code; output: " + output.take(3000))
                ToolResult(code == 0, "Command: " + command + " " + args.joinToString(" ") +
                    "\nProject: " + relative.ifBlank { "." } + "\nExit code: " + code + "\n\n" + output,
                    if (code == 0) null else "command_failed")
            }
        } catch (cancelled: CancellationException) {
            cancel()
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.error("WorkspaceCommand", "Command execution failed", error)
            if (request.arguments["command"].orEmpty().trim().lowercase() in JAVA_LAUNCHER_COMMANDS &&
                error is java.io.IOException && (error.message.orEmpty().contains("permission denied", true) ||
                    error.message.orEmpty().contains("eacces", true))) {
                val launcher = javaLauncherFile()
                ToolResult(
                    false,
                    "Android denied execution of the packaged OpenJDK launcher at " + launcher.absolutePath + ". " +
                        "This usually means the APK native library was not extracted as an executable file or the device mounted its native library directory noexec. " +
                        "Oreshnik does not execute Java from filesDir. Reinstall a build packaged with android:extractNativeLibs=true and the ABI-matched libjava_exec.so, then use Settings > Extract / repair bundled tools. " +
                        "Original error: " + (error.message ?: error.javaClass.simpleName),
                    "java_launcher_exec_denied"
                )
            } else {
                ToolResult(false, error.message ?: "Command execution failed", "command_runner_error")
            }
        } finally {
            active.compareAndSet(process, null)
            log?.delete()
        }
    }

    private fun runFileInspection(project: File, args: List<String>): ToolResult {
        if (args.isEmpty()) return ToolResult(false, "Usage: file <path> [path ...]", "invalid_arguments")
        val output = args.map { argument ->
            val target = File(project, argument).canonicalFile
            require(target.path == project.canonicalPath || target.path.startsWith(project.canonicalPath + File.separator)) {
                "Path escapes the selected project: $argument"
            }
            require(target.exists()) { "File does not exist: $argument" }
            if (target.isDirectory) return@map "$argument: directory"
            val bytes = ByteArray(16)
            val count = target.inputStream().use { it.read(bytes) }.coerceAtLeast(0)
            fun startsWith(vararg signature: Int): Boolean =
                count >= signature.size && signature.indices.all { (bytes[it].toInt() and 0xff) == signature[it] }
            val kind = when {
                startsWith(0x7f, 0x45, 0x4c, 0x46) -> "ELF executable or shared object"
                startsWith(0x50, 0x4b, 0x03, 0x04) || startsWith(0x50, 0x4b, 0x05, 0x06) -> "ZIP archive (APK/JAR may use this format)"
                startsWith(0x64, 0x65, 0x78, 0x0a) -> "Dalvik DEX bytecode"
                startsWith(0x89, 0x50, 0x4e, 0x47) -> "PNG image"
                startsWith(0xff, 0xd8, 0xff) -> "JPEG image"
                startsWith(0x25, 0x50, 0x44, 0x46) -> "PDF document"
                startsWith(0x1f, 0x8b) -> "GZIP compressed data"
                startsWith(0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c) -> "7-Zip archive"
                startsWith(0x53, 0x51, 0x4c, 0x69, 0x74, 0x65) -> "SQLite database"
                count == 0 -> "empty file"
                bytes.take(count).all { (it.toInt() and 0xff) in listOf(9, 10, 13) || (it.toInt() and 0xff) in 32..126 } -> "text data"
                else -> "unknown binary data"
            }
            "$argument: $kind (${target.length()} bytes)"
        }
        return ToolResult(true, output.joinToString("\n"))
    }

    private fun runEmbeddedPhp(command: String, project: File, args: List<String>): ToolResult {
        if (Build.VERSION.SDK_INT < 28) {
            return ToolResult(false, "Embedded PHP 8.4 requires Android API 28 or newer on this device.", "php_api_unsupported")
        }
        val ini = File(runtimeRoot, "php/php.ini")
        if (!ini.isFile) return ToolResult(false, "Bundled PHP runtime is missing. Reinstall the current Oreshnik APK.", "php_runtime_missing")
        var temporaryScript: File? = null
        return try {
            val script: File
            val scriptArgs: List<String>
            if (command == "composer") {
                script = File(runtimeRoot, "composer/composer.phar")
                require(script.isFile) { "Bundled Composer PHAR is missing" }
                scriptArgs = args
            } else {
                require(args.isNotEmpty()) { "Usage: php <script.php> [arguments], php -r <code>, php -v, php -m or php -i" }
                when (args.first()) {
                    "-v", "--version" -> {
                        temporaryScript = File.createTempFile("oreshnik-php-version-", ".php", app.cacheDir)
                        temporaryScript!!.writeText("<?php echo 'PHP ' . PHP_VERSION . PHP_EOL;")
                        script = temporaryScript!!
                        scriptArgs = emptyList()
                    }
                    "-m" -> {
                        temporaryScript = File.createTempFile("oreshnik-php-modules-", ".php", app.cacheDir)
                        temporaryScript!!.writeText("<?php echo implode(PHP_EOL, get_loaded_extensions()) . PHP_EOL;")
                        script = temporaryScript!!
                        scriptArgs = emptyList()
                    }
                    "-i" -> {
                        temporaryScript = File.createTempFile("oreshnik-php-info-", ".php", app.cacheDir)
                        temporaryScript!!.writeText("<?php phpinfo();")
                        script = temporaryScript!!
                        scriptArgs = emptyList()
                    }
                    "-r" -> {
                        require(args.size >= 2) { "Usage: php -r <code>" }
                        val code = args[1].removePrefix("<?php").removeSuffix("?>")
                        temporaryScript = File.createTempFile("oreshnik-php-inline-", ".php", app.cacheDir)
                        temporaryScript!!.writeText("<?php\n" + code)
                        script = temporaryScript!!
                        scriptArgs = args.drop(2)
                    }
                    else -> {
                        script = File(project, args.first()).canonicalFile
                        require(script.path.startsWith(project.canonicalPath + File.separator) || script == project) {
                            "PHP script must stay inside the selected project"
                        }
                        require(script.isFile) { "PHP script not found: " + args.first() }
                        scriptArgs = args.drop(1)
                    }
                }
            }
            val phpHome = File(home, "php-home").apply { mkdirs() }
            File(phpHome, ".composer").mkdirs()
            File(phpHome, "tmp").mkdirs()
            val raw = PhpRunner().runPhpFile(script.absolutePath, ini.absolutePath, project.absolutePath, phpHome.absolutePath, scriptArgs.toTypedArray())
            val exitMarker = raw.substringBefore('\n')
            val exitCode = exitMarker.removePrefix("EXIT:").toIntOrNull() ?: 1
            val output = raw.substringAfter('\n', "")
            ToolResult(exitCode == 0, "Command: " + command + " " + args.joinToString(" ") +
                "\nRuntime: embedded PHP 8.4" + "\nExit code: " + exitCode + "\n\n" + output.takeLast(MAX_OUTPUT),
                if (exitCode == 0) null else "php_execution_failed")
        } catch (error: Throwable) {
            AppFileLogger.error("PHP", "Embedded PHP execution failed", error)
            ToolResult(false, "Embedded PHP error: " + (error.message ?: error.javaClass.simpleName), "php_runtime_error")
        } finally {
            temporaryScript?.delete()
        }
    }

    private fun runEmbeddedPython(command: String, project: File, args: List<String>, timeout: Long): ToolResult {
        return try {
            if (!Python.isStarted()) Python.start(AndroidPlatform(app))
            val payload = Python.getInstance().getModule("aicn_runner")
                .callAttr("run_command", command, project.absolutePath, JSONArray(args).toString(), timeout.toInt()).toString()
            val result = JSONObject(payload)
            val exitCode = result.optInt("exit_code", 1)
            val output = result.optString("output", "(no output)").takeLast(MAX_OUTPUT)
            ToolResult(exitCode == 0, "Command: " + command + " " + args.joinToString(" ") +
                "\nRuntime: bundled CPython 3.13\nProject: " + project.absolutePath +
                "\nExit code: " + exitCode + "\n\n" + output,
                if (exitCode == 0) null else "python_execution_failed")
        } catch (error: Exception) {
            AppFileLogger.error("Python", "Embedded Python execution failed", error)
            ToolResult(false, "Embedded Python error: " + (error.message ?: error.javaClass.simpleName), "python_runtime_error")
        }
    }
    private fun runEmbeddedGrep(project: File, args: List<String>): ToolResult {
        return try {
            var ignoreCase = false
            var showLineNumbers = false
            var invert = false
            var recursive = false
            var listFiles = false
            var fixed = false
            var extended = false
            val positional = mutableListOf<String>()
            var options = true
            args.forEach { arg ->
                if (options && arg == "--") options = false
                else if (options && arg.startsWith("-") && arg != "-") {
                    arg.drop(1).forEach { flag ->
                        when (flag) {
                            'i' -> ignoreCase = true
                            'n' -> showLineNumbers = true
                            'v' -> invert = true
                            'r', 'R' -> recursive = true
                            'l' -> listFiles = true
                            'F' -> fixed = true
                            'E' -> extended = true
                            else -> error("Unsupported grep option: -$flag")
                        }
                    }
                } else positional += arg
            }
            require(positional.isNotEmpty()) { "Usage: grep [-invrRlFE] PATTERN [FILE or DIRECTORY...]" }
            val pattern = positional.first()
            val regex = Regex(if (fixed) Regex.escape(pattern) else pattern,
                if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
            val targets = positional.drop(1).ifEmpty { listOf(".") }
            val files = mutableListOf<File>()
            fun collect(file: File) {
                if (files.size >= 10000) return
                if (file.isFile) files += file
                else if (file.isDirectory && recursive) file.listFiles()?.forEach(::collect)
            }
            targets.forEach { target ->
                val file = File(project, target).canonicalFile
                require(file.path == project.canonicalPath || file.path.startsWith(project.canonicalPath + File.separator)) {
                    "grep paths must stay inside the selected project"
                }
                collect(file)
            }
            val output = StringBuilder()
            var matches = 0
            files.forEach { file ->
                if (file.length() > 2_000_000) return@forEach
                val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
                if (content.indexOf('\u0000') >= 0) return@forEach
                content.lineSequence().forEachIndexed { index, line ->
                    val found = regex.containsMatchIn(line)
                    if (found.xor(invert)) {
                        matches++
                        if (output.length < MAX_OUTPUT) {
                            if (listFiles) output.append(file.relativeTo(project).path).append('\n')
                            else {
                                if (files.size > 1) output.append(file.relativeTo(project).path).append(':')
                                if (showLineNumbers) output.append(index + 1).append(':')
                                output.append(line).append('\n')
                            }
                        }
                    }
                }
                if (listFiles && matches > 0 && output.isNotEmpty() && !output.endsWith("\n")) output.append('\n')
            }
            ToolResult(matches > 0, "grep: $matches matching line(s)\n" + output.toString().take(MAX_OUTPUT),
                if (matches > 0) null else "grep_no_matches")
        } catch (error: Exception) {
            AppFileLogger.error("WorkspaceGrep", "Workspace search failed", error)
            ToolResult(false, "grep: ${error.message}", "grep_error")
        }
    }

    private fun isHeadlessToolAvailable(command: String): Boolean {
        if (command in PYTHON_SECURITY_TOOLS) {
            val dir = File(runtimeRoot, "security-tools/python")
            val relative = when (command) {
                "sqlmap" -> "sqlmap/sqlmap.py"
                "dirsearch" -> "dirsearch/dirsearch.py"
                "wafw00f" -> "wafw00f/main.py"
                "commix" -> "commix/commix.py"
                "xsstrike" -> "xsstrike/xsstrike.py"
                else -> return false
            }
            return File(dir, relative).isFile
        }
        return isCommandRuntimeReady(command)
    }

    /**
     * The executable itself is APK-extracted under nativeLibraryDir. Some commands also need
     * data/JARs copied to filesDir; checking only the .so would advertise a half-installed tool.
     */
    private fun isCommandRuntimeReady(command: String): Boolean {
        val executable = resolve(command) ?: return false
        if (!executable.isFile || !executable.canExecute()) return false
        return when (command) {
            "ssh", "sftp", "scp" -> File(runtimeRoot, "network/bin/$command").isFile &&
                File(runtimeRoot, "network/lib").isDirectory
            "curl", "ftp" -> File(runtimeRoot, "network/bin/curl").isFile &&
                File(runtimeRoot, "network/lib").isDirectory
            "smb2-ls", "smb2-cp" -> File(runtimeRoot, "network/bin/$command").isFile
            "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider" ->
                File(runtimeRoot, "security-tools/rizin/bin/rizin").isFile
            "frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf" ->
                File(runtimeRoot, "security-tools/bin/$command").isFile
            "r2", "radare2" -> File(runtimeRoot, "radare2/bin/r2").isFile &&
                File(app.filesDir, "r2work/radare2/plugins").isDirectory
            else -> true
        }
    }

    private fun authorizedSecurityTargets(): List<String> = app
        .getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
        .getString("security_scope_hosts", "").orEmpty()
        .split(Regex("[,\\s;]+"))
        .map { it.trim().lowercase().removePrefix("https://").removePrefix("http://").substringBefore('/').removePrefix("*.").trim('.') }
        .filter { it.isNotBlank() && it.matches(Regex("(?i)([a-z0-9-]+[.])*[a-z0-9-]+|[0-9]{1,3}([.][0-9]{1,3}){3}")) }
        .distinct()

    private fun validateAuthorizedSecurityTarget(command: String, args: List<String>) {
        val scopes = authorizedSecurityTargets()
        require(scopes.isNotEmpty()) {
            "Security tools are blocked: configure authorized domains/IPs in Settings > Authorized target scope."
        }
        require(args.none { it.lowercase() in setOf("-l", "--list", "-list", "--input-list", "-input-file", "--targets") }) {
            "Bulk target lists are disabled. Run one explicitly scoped target at a time."
        }
        val candidates = args.mapNotNull { token ->
            val value = token.trim().trim('"', ',')
            val host = runCatching {
                if (value.startsWith("http://", true) || value.startsWith("https://", true)) java.net.URI(value).host
                else if (value.matches(Regex("(?i)([a-z0-9-]+[.])*[a-z0-9-]+|[0-9]{1,3}([.][0-9]{1,3}){3}"))) value
                else null
            }.getOrNull()?.lowercase()
            host?.takeIf { it.isNotBlank() }
        }.distinct()
        require(candidates.size == 1) {
            "Provide exactly one URL/domain/IP target per run. Target lists and ambiguous multi-target commands are blocked."
        }
        val host = candidates.single()
        require(scopes.any { scope -> host == scope || host.endsWith(".$scope") }) {
            "Target $host is outside the user-configured authorized scope: ${scopes.joinToString()}"
        }
        if (command in setOf("sqlmap", "commix", "xsstrike")) {
            val blocked = setOf("--dump", "--dump-all", "--passwords", "--os-shell", "--os-pwn", "--sql-shell",
                "--file-read", "--file-write", "--file-dest", "--reg-read", "--reg-add", "--reg-del",
                "--udf-inject", "--priv-esc", "--cleanup", "--all")
            require(args.none { it.lowercase() in blocked }) {
                "Data extraction, command execution, file access and destructive exploitation options are blocked by Oreshnik."
            }
        }
        AppFileLogger.info("SecurityScope", "Scoped tool invocation: $command target=$host")
    }

    /** Runs host-only analysis tools through the app's bundled SSH client without a Termux dependency. */
    private suspend fun executeRemoteTool(project: File, args: List<String>, timeout: Long): ToolResult {
        fun option(name: String): String? {
            val index = args.indexOf(name)
            return if (index >= 0) args.getOrNull(index + 1) else null
        }
        val host = option("--host").orEmpty()
        val tool = option("--tool").orEmpty().lowercase()
        require(host.matches(Regex("[A-Za-z0-9._-]+@[A-Za-z0-9.-]+|[A-Za-z0-9.-]+"))) {
            "remote-tool requires --host user@host; optional --identity .ssh/id_ed25519 selects a private key stored inside the selected project."
        }
        val allowedTools = setOf("frida", "frida-ps", "frida-trace", "frida-discover", "frida-ls-devices", "pwndbg", "wpscan", "nikto")
        require(tool in allowedTools) { "Remote tool is not allowlisted. Supported: " + allowedTools.joinToString() }
        val separator = args.indexOf("--")
        require(separator >= 0 && separator < args.lastIndex) {
            "Usage: remote-tool --host user@host --identity .ssh/id_ed25519 --tool wpscan -- --url https://authorized.example.com"
        }
        var remoteArgs = args.drop(separator + 1)
        if (tool == "wpscan" || tool == "nikto") validateAuthorizedSecurityTarget(tool, remoteArgs)
        val identityFile = option("--identity")?.takeIf { it.isNotBlank() }?.let { identityArg ->
            val identity = File(project, identityArg).canonicalFile
            require(identity.isFile && identity.path.startsWith(project.canonicalPath + File.separator)) {
                "SSH identity must be a private-key file inside the selected project folder."
            }
            identity.setReadable(false, false)
            identity.setWritable(false, false)
            identity.setReadable(true, true)
            identity.setWritable(true, true)
            identity
        }
        val remoteExecutable = if (tool == "pwndbg") "gdb" else tool
        val effectiveArgs = if (tool == "pwndbg") listOf("--quiet", "--batch") + remoteArgs else remoteArgs
        val remoteCommand = (listOf(remoteExecutable) + effectiveArgs).joinToString(" ") { shellQuote(it) }
        val sshArgs = mutableListOf(
            "-T", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=accept-new",
            "-o", "ConnectTimeout=12"
        )
        identityFile?.let { sshArgs += listOf("-i", it.absolutePath) }
        sshArgs += listOf(host, remoteCommand)
        AppFileLogger.info("RemoteToolBridge", "Starting SSH tool bridge: tool=$tool host=$host")
        return execute(ToolRequest(mapOf(
            "action" to "run", "project" to project.absolutePath,
            "command" to "ssh", "args" to JSONArray(sshArgs).toString(),
            "timeout_seconds" to timeout.toString()
        )))
    }

    /**
     * Read-only process metadata inspection. Android permissions and SELinux remain authoritative.
     * No process memory writes, /proc/<pid>/mem access or code injection are exposed here.
     */
    private fun runProcessInspection(command: String, args: List<String>): ToolResult {
        if (args.size > 1) return ToolResult(false, "Usage: $command [pid|self]", "invalid_arguments")
        val target = args.firstOrNull()?.trim().orEmpty().ifBlank { "self" }
        val pid = if (target == "self") android.os.Process.myPid().toString() else {
            if (!target.matches(Regex("[0-9]{1,10}"))) {
                return ToolResult(false, "Process target must be a numeric PID or self.", "invalid_pid")
            }
            target.toLongOrNull()?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toString()
                ?: return ToolResult(false, "Process PID is outside the supported range.", "invalid_pid")
        }
        val procFile = when (command) {
            "proc-maps" -> File("/proc/" + pid + "/maps")
            "proc-smaps" -> File("/proc/" + pid + "/smaps_rollup").takeIf { it.isFile } ?: File("/proc/" + pid + "/smaps")
            "proc-status" -> File("/proc/" + pid + "/status")
            else -> return ToolResult(false, "Unsupported process inspection command.", "unsupported_command")
        }
        if (!procFile.isFile) {
            return ToolResult(false, "Read-only process metadata is unavailable for PID $pid. The process may have exited or Android may restrict access.", "proc_unavailable")
        }
        return try {
            val output = buildString {
                appendLine("Read-only process inspection")
                appendLine("Command: $command")
                appendLine("PID: " + pid + if (target == "self") " (this Oreshnik process)" else "")
                appendLine("Source: " + procFile.absolutePath)
                appendLine()
                var count = 0
                var truncated = false
                procFile.bufferedReader().use { reader ->
                    while (count < 2400 && length < 60000) {
                        val line = reader.readLine() ?: break
                        appendLine(line)
                        count++
                    }
                    truncated = reader.readLine() != null
                }
                if (truncated) appendLine("[Output truncated at 2,400 lines / 60,000 characters.]")
            }
            ToolResult(true, output)
        } catch (error: SecurityException) {
            ToolResult(false, "Android denied read-only access to PID $pid metadata: " + (error.message ?: "permission denied"), "proc_access_denied")
        } catch (error: Exception) {
            ToolResult(false, "Unable to read PID $pid metadata: " + (error.message ?: error.javaClass.simpleName), "proc_read_failed")
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun runBundledPythonTool(command: String, project: File, args: List<String>, timeout: Long): ToolResult {
        val base = File(runtimeRoot, "security-tools/python")
        val relative = when (command) {
            "sqlmap" -> "sqlmap/sqlmap.py"
            "dirsearch" -> "dirsearch/dirsearch.py"
            "wafw00f" -> "wafw00f/main.py"
            "commix" -> "commix/commix.py"
            "xsstrike" -> "xsstrike/xsstrike.py"
            else -> return ToolResult(false, "Unsupported Python security tool: $command", "tool_not_found")
        }
        val script = File(base, relative)
        if (!script.isFile) return ToolResult(false, "$command source bundle is missing: ${script.absolutePath}", "runtime_missing")
        val packages = File(base, "site-packages")
        val scriptPath = org.json.JSONObject.quote(script.absolutePath)
        val packagesPath = org.json.JSONObject.quote(packages.absolutePath)
        val argsJson = org.json.JSONObject.quote(JSONArray(args).toString())
        val code = "import json,runpy,sys; sys.path.insert(0,$packagesPath); sys.path.insert(0," +
            org.json.JSONObject.quote(base.absolutePath) + "); sys.path.insert(0," + org.json.JSONObject.quote(script.parentFile.absolutePath) + "); sys.argv=[" + scriptPath +
            "]+json.loads(" + argsJson + "); runpy.run_path(" + scriptPath + ",run_name='__main__')"
        return runEmbeddedPython("python", project, listOf("-c", code), timeout)
    }

    /**
     * Returns only PackageManager-extracted native entrypoints or trusted system executables.
     * Never exec a copied binary from filesDir/cacheDir: this device's SELinux policy denies
     * app_data_file entrypoints even when the POSIX execute bit is set.
     */
    private fun resolve(command: String): File? {
        if (command in JAVA_LAUNCHER_COMMANDS) {
            val java = javaLauncherFile()
            val toolReady = isJavaRuntimeVerified() && when (command) {
                "kotlinc", "kotlin" -> File(kotlinHome, "lib/kotlin-compiler.jar").isFile &&
                    File(kotlinHome, "bin/kotlinc").isFile && File(kotlinHome, "bin/kotlin").isFile
                "jadx" -> File(runtimeRoot, "decompilers/jadx/lib").isDirectory &&
                    File(runtimeRoot, "decompilers/jadx/lib").listFiles()?.any { it.extension == "jar" } == true
                "apktool" -> File(runtimeRoot, "decompilers/apktool/apktool_3.0.3.jar").isFile
                "smali" -> File(runtimeRoot, "security-tools/reverse/smali.jar").isFile
                "baksmali", "dexdump" -> File(runtimeRoot, "security-tools/reverse/baksmali.jar").isFile
                else -> true
            }
            return java.takeIf { toolReady && it.isFile && it.canExecute() }
        }

        val nativeExecutableName = when {
            command == "r2" || command == "radare2" -> "libexec_r2.so"
            command in setOf("rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider") -> "libexec_sec_rizin.so"
            command in setOf("frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf") -> "libexec_sec_$command.so"
            command == "ftp" || command == "curl" -> "libexec_net_curl.so"
            command in setOf("ssh", "sftp", "scp", "smb2-ls", "smb2-cp") -> "libexec_net_$command.so"
            command in setOf("7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim",
                "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "file", "fd", "xxd", "ncat", "socat",
                "bvi", "bmore", "aapt2", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza",
                "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps",
                "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool") -> "libexec_net_$command.so"
            else -> null
        }
        if (nativeExecutableName != null) {
            val executable = File(app.applicationInfo.nativeLibraryDir, nativeExecutableName)
            return executable.takeIf { it.isFile && it.canExecute() }
        }
        if (command == "node" || command == "npm" || command == "npx") {
            val executable = File(app.applicationInfo.nativeLibraryDir, "libnode_exec.so")
            if (!executable.isFile || !executable.canExecute()) return null
            if (command == "npm" || command == "npx") {
                val cliName = if (command == "npm") "npm-cli.js" else "npx-cli.js"
                if (!File(runtimeRoot, "node/lib/node_modules/npm/bin/$cliName").isFile) return null
            }
            return executable
        }

        // Only fall back to Android's own executable search path. Never resolve an ELF from
        // Oreshnik's writable filesDir/cacheDir, even if such a path happens to be in PATH.
        val appPrivateRoots = listOf(app.filesDir, app.cacheDir).map { it.canonicalPath + File.separator }
        return System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .asSequence().filter { it.isNotBlank() }
            .map { File(it, command) }
            .firstOrNull { candidate ->
                candidate.isFile && candidate.canExecute() &&
                    runCatching { appPrivateRoots.none { root -> candidate.canonicalPath.startsWith(root) } }.getOrDefault(false)
            }
    }

    private fun isEmbeddedPhpReady(): Boolean {
        val nativeDir = File(app.applicationInfo.nativeLibraryDir)
        return File(runtimeRoot, "php/php.ini").isFile &&
            File(nativeDir, "libphp.so").isFile &&
            File(nativeDir, "libnative-lib.so").isFile
    }
    private fun runtimeCommands(): Map<String, File?> = COMMANDS.associateWith { command ->
        resolve(command)?.takeIf { isCommandRuntimeReady(command) }
    }


    private suspend fun executePipeline(request: ToolRequest): ToolResult {
        val steps = runCatching { JSONArray(request.arguments["steps"].orEmpty()) }.getOrElse {
            return ToolResult(false, "Pipeline steps must be a JSON array.", "invalid_pipeline")
        }
        if (steps.length() == 0 || steps.length() > 12) return ToolResult(false, "A pipeline must contain between 1 and 12 steps.", "invalid_pipeline")
        val project = request.arguments["project"].orEmpty()
        val timeout = request.arguments["timeout_seconds"].orEmpty().ifBlank { "300" }
        var previousFile: File? = null
        val handoffFiles = mutableListOf<File>()
        var finalStepSucceeded = true
        var anyStepFailed = false
        var lastStepRole = "run"
        var recoveryVerified = false
        val report = StringBuilder()
        for (index in 0 until steps.length()) {
            val step = steps.optJSONObject(index) ?: return ToolResult(false, "Pipeline step " + (index + 1) + " is not an object.", "invalid_pipeline")
            val command = step.optString("command").trim().lowercase()
            if (command.isBlank()) return ToolResult(false, "Pipeline step " + (index + 1) + " has no command.", "invalid_pipeline")
            val role = step.optString("role", "run").trim().lowercase().ifBlank { "run" }
            if (role !in setOf("run", "verify", "diagnose", "repair")) {
                return ToolResult(false, "Pipeline step " + (index + 1) + " has an invalid role. Use run, diagnose, repair or verify.", "invalid_pipeline")
            }
            val argsArray = step.optJSONArray("args")
                ?: return ToolResult(false, "Pipeline step ${index + 1} must include an args array (use [] when no arguments are needed).", "invalid_pipeline")
            val args = (0 until argsArray.length()).map { argIndex ->
                val value = argsArray.opt(argIndex)
                (if (value == null || value == JSONObject.NULL) "" else value.toString())
                    .replace("{{previous_output_file}}", previousFile?.absolutePath.orEmpty())
            }
            val argsJson = JSONArray().apply { args.forEach { put(it) } }.toString()
            val stepRequest = ToolRequest(mapOf(
                "action" to "run", "project" to project, "command" to command,
                "args" to argsJson, "timeout_seconds" to timeout,
                "input_file" to (previousFile?.absolutePath ?: "")
            ))
            val result = execute(stepRequest)
            finalStepSucceeded = result.success
            lastStepRole = role
            if (!result.success) {
                anyStepFailed = true
                recoveryVerified = false
            } else if (role == "verify" && anyStepFailed && step.optBoolean("recovers_previous_failures", false)) {
                recoveryVerified = true
            }
            val label = step.optString("label").ifBlank { command }
            report.append("STEP ").append(index + 1).append(" [").append(role).append("]: ").append(label)
                .append(if (result.success) " · completed\n" else " · failed\n")
                .append(result.output.take(12000)).append("\n\n")
            val outputFile = File(app.cacheDir, "oreshnik-pipeline-" + UUID.randomUUID() + ".txt")
            outputFile.writeText(result.output.take(48000))
            previousFile = outputFile
            handoffFiles += outputFile
            if (!result.success) AppFileLogger.error("WorkspacePipeline", "Pipeline step ${index + 1} ($label) failed: ${result.errorCode ?: "unknown"}")
            if (!result.success && !step.optBoolean("continue_on_error", false)) {
                handoffFiles.forEach { it.delete() }
                return ToolResult(false, report.toString() + "Pipeline stopped after this failed step. A recovery or verification step may continue only when configured with continue_on_error=true.", result.errorCode ?: "pipeline_step_failed")
            }
        }
        handoffFiles.forEach { it.delete() }
        val pipelineSucceeded = finalStepSucceeded && (!anyStepFailed || (lastStepRole == "verify" && recoveryVerified))
        val summary = when {
            pipelineSucceeded && anyStepFailed -> "Pipeline recovered from an earlier failure and the final verification step succeeded."
            pipelineSucceeded -> "Pipeline completed successfully."
            anyStepFailed -> "Pipeline did not pass: an earlier step failed and no successful final verification explicitly confirmed recovery."
            else -> "Pipeline failed in its final step."
        }
        return ToolResult(pipelineSucceeded, report.toString() + summary, if (pipelineSucceeded) null else "pipeline_not_verified")
    }

    private fun categoryForCommand(command: String): String? = when (command) {
        "runtime-doctor", "runtime-smoke-test", "runtime-repair" -> "developer"
        "gdb", "gdbserver", "ltrace", "pmap", "pagemon", "pgrep", "ps", "top", "procs", "pstree", "btop", "nmon", "htop", "strace", "bpftool",
        "proc-maps", "proc-smaps", "proc-status" -> "memory_debug"
        "aapt2", "apktool", "jadx", "dexdump", "baksmali", "smali", "file", "xxd", "bvi", "bmore" -> "apk_reverse"
        "ngrep", "ncat", "socat", "dig", "dog", "curl", "wget", "openssl", "stunnel", "ssh", "sftp", "scp", "ftp", "smb2-ls", "smb2-cp", "darkhttpd", "remote-tool" -> "network"
        "r2", "radare2", "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider",
        "frida-server" -> "apk_reverse"
        "nuclei", "sqlmap", "nikto", "gobuster", "ffuf", "dirsearch", "httpx", "wafw00f", "subfinder", "commix", "xsstrike" -> "security_audit"
        "sqlite3", "rsync", "cpio", "dua", "dust", "eza", "xcp", "find", "fd", "fuser", "xz", "zstd", "funzip", "tar", "zip", "unzip", "7zz" -> "storage"
        "java" -> "developer"
        "python", "python3", "pip", "pip3", "php", "composer", "node", "npm", "npx", "kotlinc", "kotlin", "git", "make", "cmake", "ninja", "bash", "jq", "rg", "grep", "gawk", "bat", "bc", "nano", "vim", "tmux", "busybox" -> "developer"
        else -> "developer"
    }

    companion object {
        private val COMMANDS = listOf("runtime-doctor", "runtime-smoke-test", "runtime-repair", "remote-tool", "kotlinc", "kotlin", "proc-maps", "proc-smaps", "proc-status", "java", "jadx", "apktool", "binsider", "smali", "baksmali", "dexdump", "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf", "sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike", "python", "python3", "pip", "pip3", "php", "composer", "node", "npm", "npx", "r2", "radare2", "grep", "ssh", "sftp", "ftp", "curl", "smb2-ls", "smb2-cp", "scp", "7zz", "bash", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "file", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "aapt2", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool", "git", "wget", "tar", "zip", "unzip", "sqlite3", "jq", "make", "cmake", "ninja", "busybox")
        private val EMBEDDED_PYTHON_COMMANDS = setOf("python", "python3", "pip", "pip3")
        private val PROCESS_INSPECTION_COMMANDS = setOf("proc-maps", "proc-smaps", "proc-status")
        private val JAVA_LAUNCHER_COMMANDS = setOf("java", "jadx", "apktool", "smali", "baksmali", "dexdump", "kotlinc", "kotlin")
        private val PYTHON_SECURITY_TOOLS = setOf("sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike")
        private val SECURITY_NETWORK_TOOLS = setOf("nuclei", "httpx", "subfinder", "gobuster", "ffuf")
        private val HEADLESS_BUNDLE_COMMANDS = setOf(
            "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax",
            "frida-server", "binsider", "smali", "baksmali", "dexdump",
            "nuclei", "httpx", "subfinder", "gobuster", "ffuf",
            "sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike"
        )
        private val BUNDLED_RUNTIME_COMMANDS = setOf("kotlinc", "kotlin", "java", "jadx", "apktool", "binsider", "smali", "baksmali", "dexdump", "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf", "sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike", "node", "npm", "npx", "r2", "radare2", "php", "composer", "ssh", "sftp", "scp", "ftp", "curl", "smb2-ls", "smb2-cp", "7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "aapt2", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool")
        private const val MAX_OUTPUT = 64000
    }
}
