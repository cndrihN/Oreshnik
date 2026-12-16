package com.cndrih.oreshnik.tools

import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.OreshnikApplication
import com.cndrih.oreshnik.data.AdaptiveResourceManager

import android.content.Context
import android.os.Build
import android.net.ConnectivityManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Direct launches are project-confined; shell and embedded-interpreter code is executable user code, not a sandbox. */
class WorkspaceCommandTool(context: Context, private val workspaceAccess: WorkspaceFolderAccess = WorkspaceFolderAccess(context), private val rootAccessManager: com.cndrih.oreshnik.device.RootAccessManager? = null) : AgentTool {
    private val app = context.applicationContext
    private val resourceManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        (app as? OreshnikApplication)?.adaptiveResourceManager ?: AdaptiveResourceManager(app)
    }
    private val workspace = workspaceAccess.root
    private val runtimeRoot = File(app.filesDir, "runtimes").apply { mkdirs() }
    private val installedTools = WorkspaceInstalledToolStore(app)
    private val javaHome = File(runtimeRoot, if (Build.SUPPORTED_ABIS.firstOrNull() == "x86_64") {
        "decompilers/java-21-openjdk-x86_64"
    } else {
        "decompilers/java-21-openjdk"
    })
    private val kotlinHome = File(runtimeRoot, "kotlin/kotlinc")
    private val home = File(app.filesDir, "runtime-home").apply { mkdirs() }
    private val active = AtomicReference<Process?>(null)
    private val activeCancellations = ConcurrentHashMap.newKeySet<AtomicBoolean>()
    private val activeEmbeddedThreads = ConcurrentHashMap.newKeySet<Thread>()
    @Volatile private var sdkRootCache: File? = null
    @Volatile private var sdkRootCacheExpiresAt = 0L
    private val sdkRootCacheLock = Any()
    @Volatile private var runtimeCommandCache: Map<String, File?>? = null
    @Volatile private var runtimeCommandCacheExpiresAt = 0L
    private val runtimeCommandCacheLock = Any()
    @Volatile var onProgress: ((String) -> Unit)? = null

    override val descriptor = ToolDescriptor(
        id = "workspace_command",
        name = "Project runtimes and network tools",
        description = "Workspace preview/capability control tool. It is advertised to the model as workspace_preview_control. Use workspace_command_run for one direct command (both command and args are required) and workspace_command_pipeline for coordinated steps (command and args are required in every step). Use workspace_preview_control action=capabilities to discover installed commands and enabled Settings categories. For JADX, use command=jadx and provide the input APK/Dex/JAR/AAB file in args, for example args=[\"-d\",\"decompiled\",\"app.apk\"]; if exactly one supported input file exists in the project and args omit it, Oreshnik selects that file, otherwise specify the intended input explicitly. Use workspace_command_pipeline for up to 12 coordinated steps; preview_start/preview_status/preview_stop control a loopback-only static-file preview. Disabled categories block direct top-level commands; they do not sandbox child commands invoked by shells or interpreters. Scanner target checks are best-effort validation of recognized direct-command flags, not a network boundary. Only test systems you own or are explicitly authorized to assess. Pipeline roles are run, diagnose, repair and verify. Failed steps can continue only with continue_on_error=true, and an earlier failure is counted as recovered only after a successful final verify step explicitly sets recovers_previous_failures=true. Verify file edits, builds and repairs with an independent tool rather than trusting a completion message. Read-only proc-maps, proc-smaps and proc-status inspect only OS-permitted process metadata; they do not edit memory or inject code. Other bundled runtimes include CPython/pip; Python 3.13 is an embedded Chaquopy adapter, not a standalone shell executable. Invoke python/python3/pip/pip3 directly through workspace_command_run; do not try to launch it from bash, nohup or another child process. Embedded Git via Eclipse JGit 7.8.1 (local repositories and HTTPS remotes). Invoke Git through workspace_command_run with command=git and subcommands in args; Git is embedded and is not a standalone shell executable. Other runtimes include Android Node.js/npm and embedded PHP/Composer. For Laravel, call workspace_command_run directly with command=composer and args=[\"install\",\"--no-scripts\"] (or [\"update\",\"--no-scripts\"]); then run Artisan directly with command=php and args=[\"artisan\",\"package:discover\"] or the required Artisan task. Composer lifecycle scripts that spawn a standalone php child process are not supported by the embedded adapter, so suppress those hooks during Composer and invoke Artisan separately. For new projects use composer args=[\"create-project\",\"laravel/laravel\",\"project-name\",\"--no-scripts\"], then run the needed Artisan commands. PHP supports script.php, -f, -r, -v, -m, -i and no-op -e/-q flags; the bundled php.ini is fixed, so -c/-d/-n overrides are rejected explicitly. PHP and Composer are in-process adapters, not standalone shell/PATH executables: do not invoke them through bash/sh, nohup or Gradle. Run workspace_preview_control with action=capabilities to extract or repair the bundled runtime. PHP -S is not exposed; preview_start serves static files only, Android/Bionic OpenJDK 21, Kotlin CLI 2.4.21, a detected Gradle CLI when installed, Apktool, FFmpeg/FFprobe for local video and audio processing, SSH/SFTP/SCP, curl FTP/FTPS, SMB2/3, Radare2, Rizin, Smali/Baksmali and headless security tools when installed. After Settings > Android build environment installs and verifies SDK platforms 35/36 and Build Tools 36.0.0, Android/Bionic aapt/aapt2/aidl/zipalign and Java D8/R8/apksigner commands become available. On ARM64 devices, the bundled Android/Bionic Clang 21.1.8 toolchain exposes clang/clang++, LLD and LLVM binutils with the official Android NDK r30 sysroot for direct C/C++ builds. Gradle externalNativeBuild/ndk-build still uses the desktop CI builder because the NDK's Linux-host CMake/Gradle integration executables are not Android/Bionic programs. Security assessment is enabled by default. Direct scanner target checks are best-effort and do not constrain shell/interpreter code or child processes. Project code execution requires explicit permission. The embedded PHP engine runs in-process, so Stop is acknowledged after its native PHP call returns rather than forcibly terminating a running PHP script.",
        permissionLabel = "Execute approved development, build, search and network commands in the selected project folder",
        requiresNetwork = true
    )

    fun cancel() {
        activeCancellations.forEach { it.set(true) }
        activeEmbeddedThreads.forEach { it.interrupt() }
        active.get()?.let(WorkspaceProcessTreeTerminator::requestTermination)
    }

    /** Commands the agent may safely advertise: built-ins/embedded runtimes plus executables verified on this device. */
    private fun hasSecurityToolsAsset(): Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && app.assets.list("")?.contains("security-tools.zip") == true

    private fun isCategoryEnabled(category: String): Boolean {
        val categories = app.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
        if (category == "security_audit" &&
            !categories.getBoolean("security_audit_default_enabled_v1", false)) {
            // Upgrade the old default-off setting once; an explicit toggle after this is respected.
            categories.edit()
                .putBoolean("security_audit", true)
                .putBoolean("security_audit_default_enabled_v1", true)
                .apply()
        }
        return categories.getBoolean(category, true)
    }

    private fun isCommandCategoryEnabled(command: String): Boolean =
        categoryForCommand(command)?.let { isCategoryEnabled(it) } ?: true

    fun availableCommands(): List<String> {
        val ubuntu = UbuntuRuntimeManager(app)
        val ubuntuCommands = ubuntu.availableCommandNames(1200).filter(::isCommandCategoryEnabled)
        val nativeCommands = COMMANDS.filter { command ->
            isCommandCategoryEnabled(command) && when {
                command in PROCESS_INSPECTION_COMMANDS -> true
                command == "remote-tool" -> isCategoryEnabled("network") &&
                    (ubuntu.isCommandAvailable("ssh") || resolve("ssh") != null)
                command == "grep" || command == "file" -> true
                command == "frida-server" -> resolve(command)?.let { it.isFile && it.canExecute() } == true
                command in ANDROID_NATIVE_COMMANDS -> resolve(command)?.let { it.isFile && it.canExecute() } == true
                else -> false
            }
        }
        return (nativeCommands + ubuntuCommands +
            installedTools.listCommandNames().filter(::isCommandCategoryEnabled))
            .distinct().sorted()
    }

    fun capabilityReport(): String = buildString {
        appendLine("Oreshnik workspace command capability report")
        appendLine("Available commands: " + availableCommands().joinToString(", ").ifBlank { "none" })
        appendLine()
        appendLine(UbuntuRuntimeManager(app).runtimeDescription())
        appendLine()
        appendLine("Android-native integrations: " +
            (ANDROID_NATIVE_COMMANDS.filter { resolve(it)?.canExecute() == true } +
                listOf("proc-maps", "proc-smaps", "proc-status").filter { it in PROCESS_INSPECTION_COMMANDS }
            ).distinct().joinToString(", ").ifBlank { "none detected" })
        appendLine("Embedded Python: removed. Python, pip, venv and Python subprocesses execute inside Ubuntu.")
        appendLine("APK analysis, reverse-engineering and web scanning use the Ubuntu command environment.")
        appendLine("Process cancellation and output limits remain managed by Oreshnik.")
        append("Authorized security target scope: " +
            authorizedSecurityTargets().joinToString(", ").ifBlank { "not configured; active security tests are blocked" })
    }

    fun runtimeStatus(): String = buildString {
        appendLine(UbuntuRuntimeManager(app).runtimeDescription())
        appendLine("Android/Bionic integration: " +
            ANDROID_NATIVE_COMMANDS.filter { resolve(it)?.canExecute() == true }
                .joinToString(", ").ifBlank { "only required launcher integrations" })
        appendLine("User-installed tools: " +
            installedTools.listCommandNames().joinToString(", ").ifBlank { "none" })
    }

    fun runtimeDetails(): String = buildString {
        appendLine(UbuntuRuntimeManager(app).runtimeDescription())
        appendLine("Ubuntu root: " + UbuntuRuntimeManager(app).rootfs.absolutePath)
        appendLine("Android ABI: " + (Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"))
        appendLine("Android-native command adapters: " +
            ANDROID_NATIVE_COMMANDS.filter { resolve(it)?.canExecute() == true }.joinToString(", ").ifBlank { "none detected" })
        appendLine("Installed custom tools: " +
            installedTools.listCommandNames().joinToString(", ").ifBlank { "none" })
        appendLine("Security target scope: " +
            authorizedSecurityTargets().joinToString(", ").ifBlank { "not configured" })
    }

    private fun authorizedSecurityTargets(): List<String> = WorkspaceSecurityTargetPolicy.authorizedScopes(
        app.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
            .getString("security_scope_hosts", "").orEmpty()
    )

    private fun validateAuthorizedSecurityTarget(command: String, args: List<String>) {
        val host = WorkspaceSecurityTargetPolicy.validate(command, args, authorizedSecurityTargets())
        AppFileLogger.info("SecurityScope", "Scoped direct scanner invocation: $command target=$host")
    }

    /** Runs host-only analysis tools through the app's bundled SSH client without a Termux dependency. */
    private suspend fun executeRemoteTool(project: File, args: List<String>, timeout: Long): ToolResult {
        fun option(name: String): String? {
            val index = args.indexOf(name)
            return if (index >= 0) args.getOrNull(index + 1) else null
        }
        val host = option("--host").orEmpty()
        val tool = option("--tool").orEmpty().lowercase()
        require(WorkspaceSecurityTargetPolicy.isValidSshTargetHost(host)) {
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
            "action" to "run", "project" to project.relativeTo(workspace.canonicalFile).path.ifBlank { "." },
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

    /** Uses Android's active network resolver configuration rather than assuming /etc/resolv.conf exists. */
    private fun activeNetworkDnsServers(): List<String> = runCatching {
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching emptyList()
        val network = manager.activeNetwork ?: return@runCatching emptyList()
        manager.getLinkProperties(network)?.dnsServers.orEmpty()
            .filterNot { it.isAnyLocalAddress || it.isMulticastAddress }
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private suspend fun runBundledPythonTool(command: String, project: File, args: List<String>, timeout: Long): ToolResult {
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
        val scriptDirectory = script.parentFile ?: base
        val code = "import json,runpy,sys; sys.path.insert(0,$packagesPath); sys.path.insert(0," +
            org.json.JSONObject.quote(base.absolutePath) + "); sys.path.insert(0," + org.json.JSONObject.quote(scriptDirectory.absolutePath) + "); sys.argv=[" + scriptPath +
            "]+json.loads(" + argsJson + "); runpy.run_path(" + scriptPath + ",run_name='__main__')"
        return runEmbeddedPython("python", project, listOf("-c", code), timeout)
    }

    /**
     * Expose APK-extracted native command launchers under normal command names for child shells.
     * Runtime data in filesDir may be on a noexec mount; the APK nativeLibraryDir launchers are executable.
     */
    private fun nativeCommandPath(): File {
        val directory = File(app.cacheDir, "workspace-native-command-path").apply { mkdirs() }
        val nativeDirectory = File(app.applicationInfo.nativeLibraryDir)
        nativeDirectory.listFiles().orEmpty()
            .filter { it.isFile && it.canExecute() && it.name.startsWith("libexec_") && it.name.endsWith(".so") }
            .forEach { executable ->
                val commandName = executable.name
                    .removePrefix("libexec_net_")
                    .removePrefix("libexec_sec_")
                    .removePrefix("libexec_")
                    .removeSuffix(".so")
                val aliases = when (commandName) {
                    "curl" -> listOf("curl", "ftp")
                    "media_ffmpeg", "media_ffprobe" -> listOf(commandName.removePrefix("media_"))
                    "clang" -> listOf("clang", "clang++", "clang-21", "clang++-21")
                    "lld" -> listOf("lld", "ld.lld")
                    "r2" -> listOf("r2", "radare2")
                    "rizin" -> listOf("rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax")
                    else -> listOf(commandName)
                }
                aliases.filter { it.isNotBlank() }.forEach { alias ->
                    val link = File(directory, alias)
                    val alreadyLinked = link.exists() && runCatching {
                        link.canonicalPath == executable.canonicalPath
                    }.getOrDefault(false)
                    if (!alreadyLinked) {
                        runCatching { android.system.Os.remove(link.absolutePath) }
                        runCatching { android.system.Os.symlink(executable.absolutePath, link.absolutePath) }
                            .onFailure { AppFileLogger.warn("WorkspaceCommand", "Could not expose native command $alias on shell PATH: " + it.javaClass.simpleName) }
                    }
                }
            }
        val nodeExecutable = File(nativeDirectory, "libnode_exec.so")
        if (nodeExecutable.isFile && nodeExecutable.canExecute()) {
            val alias = File(directory, "node")
            val alreadyLinked = alias.exists() && runCatching {
                alias.canonicalPath == nodeExecutable.canonicalPath
            }.getOrDefault(false)
            if (!alreadyLinked) {
                runCatching { android.system.Os.remove(alias.absolutePath) }
                runCatching { android.system.Os.symlink(nodeExecutable.absolutePath, alias.absolutePath) }
                    .onFailure {
                        AppFileLogger.warn(
                            "WorkspaceCommand",
                            "Could not expose bundled Node.js on child-shell PATH: " + it.javaClass.simpleName
                        )
                    }
            }
        }
        return directory
    }

    private fun isEmbeddedPipAvailable(): Boolean =
        File(runtimeRoot, "security-tools/python/site-packages/pip/__init__.py").isFile

    private fun isEmbeddedPhpAvailable(): Boolean =
        EmbeddedPhpRuntimeAvailability.isPhpAvailable(
            runtimeRoot,
            File(app.applicationInfo.nativeLibraryDir),
            Build.VERSION.SDK_INT
        )

    private fun embeddedComposerEntrypoint(): File? =
        EmbeddedPhpRuntimeAvailability.composerEntrypoint(runtimeRoot)

    private fun isEmbeddedComposerAvailable(): Boolean =
        EmbeddedPhpRuntimeAvailability.isComposerAvailable(
            runtimeRoot,
            File(app.applicationInfo.nativeLibraryDir),
            Build.VERSION.SDK_INT
        )

    private fun invalidateRuntimeCommandCache() {
        synchronized(runtimeCommandCacheLock) {
            runtimeCommandCache = null
            runtimeCommandCacheExpiresAt = 0L
        }
    }

    private fun resolve(command: String): File? {
        // User-installed tools are resolved only from the app-private verified runtime registry.
        installedTools.resolve(command)?.let { return it }
        // These are embedded or built-in dispatch adapters, not shell binaries.
        if (command in EMBEDDED_PYTHON_COMMANDS || command in setOf("git", "grep", "file", "php", "composer")) return null
        if (command in NDK_TOOLCHAIN_COMMANDS) {
            if (Build.SUPPORTED_ABIS.firstOrNull() != "arm64-v8a") return null
            val ndkRoot = File(runtimeRoot, "ndk")
            if (!File(ndkRoot, "manifest.txt").isFile ||
                !File(ndkRoot, "sysroot/usr/include").isDirectory ||
                !File(ndkRoot, "lib/clang").isDirectory) return null
            return File(nativeCommandPath(), command).takeIf { it.isFile && it.canExecute() }
        }
        if (command in ANDROID_SDK_NATIVE_COMMANDS) {
            // APK-extracted Bionic launchers work before the optional SDK metadata/packages
            // are installed. The SDK symlink is a compatibility fallback, not the sole source.
            val bundled = File(nativeCommandPath(), command).takeIf { it.isFile && it.canExecute() }
            if (bundled != null) return bundled
            val sdk = findAndroidSdkRoot() ?: return null
            return File(sdk, "build-tools/36.0.0/" + command).takeIf { it.isFile && it.canExecute() }
        }
        if (command == "ffmpeg" || command == "ffprobe") {
            return File(nativeCommandPath(), command).takeIf { it.isFile && it.canExecute() }
        }
        val relative = when (command) {
            "java", "jadx", "apktool", "smali", "baksmali", "dexdump" -> emptyList()
            "python", "python3", "pip", "pip3" -> listOf("python/bin/" + command, "python/bin/python3", "python/bin/python")
            "node", "npm", "npx" -> emptyList()
            "r2", "radare2" -> emptyList()
            "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider" -> listOf("security-tools/rizin/bin/rizin")
            "frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf" -> listOf("security-tools/bin/$command")
            "ssh" -> listOf("network/bin/ssh")
            "sftp" -> listOf("network/bin/sftp")
            "ftp", "curl" -> listOf("network/bin/curl")
            "smb2-ls" -> listOf("network/bin/smb2-ls")
            "smb2-cp" -> listOf("network/bin/smb2-cp")
            "scp" -> listOf("network/bin/scp")
            "7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim",
            "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "file", "fd",
            "xxd", "ncat", "socat", "bvi", "bmore", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool" -> listOf("network/bin/$command")
            else -> listOf("$command/bin/$command", "bin/$command")
        }
        if (command in JAVA_LAUNCHER_COMMANDS) {
            val java = File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so")
            val toolReady = when (command) {
                "kotlinc", "kotlin" -> File(kotlinHome, "lib/kotlin-compiler.jar").isFile
            "jadx" -> File(runtimeRoot, "decompilers/jadx/lib").isDirectory &&
                    File(runtimeRoot, "decompilers/jadx/lib").listFiles()?.any { it.extension == "jar" } == true
                "apktool" -> File(runtimeRoot, "decompilers/apktool/apktool_3.0.3.jar").isFile
                "smali" -> File(runtimeRoot, "security-tools/reverse/smali.jar").isFile
                "baksmali", "dexdump" -> File(runtimeRoot, "security-tools/reverse/baksmali.jar").isFile
                "apksigner" -> File(findAndroidSdkRoot() ?: return null, "build-tools/36.0.0/lib/apksigner.jar").isFile
                "d8" -> File(findAndroidSdkRoot() ?: return null, "build-tools/36.0.0/lib/d8.jar").isFile
                "r8" -> {
                    val sdk = findAndroidSdkRoot() ?: return null
                    File(sdk, "build-tools/36.0.0/lib/r8.jar").isFile ||
                        File(sdk, "build-tools/36.0.0/lib/d8.jar").isFile
                }
                else -> true
            }
            return java.takeIf { toolReady && it.isFile && it.canExecute() }
        }
        // Resolve Rizin command aliases through their symlink paths so argv[0] is
        // rz-bin/rz-asm/etc., not the shared libexec_sec_rizin.so filename.
        if (command in RIZIN_COMMAND_ALIASES) {
            val aliasExecutable = File(nativeCommandPath(), command)
            if (aliasExecutable.isFile && aliasExecutable.canExecute()) return aliasExecutable
        }
        val nativeExecutableName = when {
            command == "r2" || command == "radare2" -> "libexec_r2.so"
            command in setOf("rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider") -> "libexec_sec_rizin.so"
            command in setOf("frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf") -> "libexec_sec_$command.so"
            command == "ftp" || command == "curl" -> "libexec_net_curl.so"
            command in setOf("ssh", "sftp", "scp", "smb2-ls", "smb2-cp") -> "libexec_net_$command.so"
            command in setOf("7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim",
                "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "file", "fd", "xxd", "ncat", "socat",
                "bvi", "bmore", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza",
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
        relative.map { File(runtimeRoot, it) }.firstOrNull { it.isFile && it.canExecute() }?.let { return it }
        return System.getenv("PATH").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
            .asSequence().map { File(it, command) }.firstOrNull { it.isFile && it.canExecute() }
    }

    private fun radare2MainLibraryDirectories(): List<File> {
        val base = File(app.filesDir, "radare2")
        if (!base.isDirectory) return emptyList()
        return base.walkTopDown().maxDepth(10).filter { directory ->
            directory.isDirectory && directory.listFiles()?.any { it.isFile && it.name == "libr_main.so" } == true
        }.toList()
    }

    private fun radare2LibraryDirectories(): List<File> {
        val base = File(app.filesDir, "radare2")
        if (!base.isDirectory) return emptyList()
        return base.walkTopDown().maxDepth(10).filter { directory ->
            directory.isDirectory && directory.listFiles()?.any { it.isFile && it.extension == "so" } == true
        }.toList()
    }

    private fun isRadare2Available(): Boolean {
        val launcher = File(app.applicationInfo.nativeLibraryDir, "libexec_r2.so")
        return launcher.isFile && launcher.canExecute() && radare2MainLibraryDirectories().isNotEmpty()
    }

    private fun androidClangArguments(command: String): List<String> {
        val ndkRoot = File(runtimeRoot, "ndk")
        val resourceRoot = File(ndkRoot, "lib/clang")
        val resourceDir = resourceRoot.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
            ?: throw IllegalStateException("The bundled Clang resource directory is missing.")
        val sysroot = File(ndkRoot, "sysroot")
        require(File(sysroot, "usr/include").isDirectory) { "The Android NDK r30 sysroot is missing." }
        AppFileLogger.functionEvent("NdkToolchain", "prepareCompiler", "READY",
            "command=$command target=aarch64-linux-android26 resource=${resourceDir.name}")
        return listOf(
            "--target=aarch64-linux-android26",
            "--sysroot=${sysroot.absolutePath}",
            "-L${File(sysroot, "usr/lib/aarch64-linux-android").absolutePath}",
            "-resource-dir=${resourceDir.absolutePath}",
            "-fuse-ld=lld",
            "-B${nativeCommandPath().absolutePath}"
        )
    }

    private fun findAndroidSdkRoot(): File? {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(sdkRootCacheLock) {
            if (now < sdkRootCacheExpiresAt) return sdkRootCache
        }
        AndroidSdkManager(app).status()
        val candidates = buildList {
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(app.filesDir, "android-sdk"))
            app.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(workspace, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        val resolved = candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
        synchronized(sdkRootCacheLock) {
            sdkRootCache = resolved
            sdkRootCacheExpiresAt = now + SDK_ROOT_CACHE_TTL_MS
        }
        return resolved
    }

    private fun runtimeCommands(): Map<String, File?> {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(runtimeCommandCacheLock) {
            if (now < runtimeCommandCacheExpiresAt) return runtimeCommandCache ?: emptyMap()
        }
        val resolved = COMMANDS.filterNot { it in setOf("git", "php", "composer") }.associateWith { resolve(it) }.toMutableMap()
        installedTools.listCommandNames().forEach { name -> resolved[name] = installedTools.resolve(name) }
        synchronized(runtimeCommandCacheLock) {
            runtimeCommandCache = resolved
            runtimeCommandCacheExpiresAt = now + RUNTIME_COMMAND_CACHE_TTL_MS
        }
        return resolved
    }


    /** Find likely decompilation inputs without scanning generated/dependency folders. */
    private fun findJadxInputs(project: File): List<File> {
        val ignoredDirectories = setOf(".git", ".gradle", ".idea", "node_modules", "vendor", "build", "decompiled")
        return project.walkTopDown()
            .maxDepth(6)
            .onEnter { directory -> directory == project || directory.name !in ignoredDirectories }
            .filter { file ->
                file.isFile && file.extension.lowercase() in
                    setOf("apk", "dex", "aar", "aab", "jar", "zip", "class", "apkm", "xapk")
            }
            .take(20)
            .map { runCatching { it.canonicalFile }.getOrNull() }
            .filterNotNull()
            .filter { it.path.startsWith(project.canonicalPath + File.separator) }
            .toList()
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
            val argsArray = step.optJSONArray("args") ?: JSONArray()
            val args = (0 until argsArray.length()).map { argIndex ->
                argsArray.optString(argIndex).replace("{{previous_output_file}}", previousFile?.absolutePath.orEmpty())
            }
            val argsJson = JSONArray().apply { args.forEach { put(it) } }.toString()
            request.onProgress?.invoke(
                ToolProgressUpdate("Running workspace pipeline", "Step " + (index + 1) + " of " + steps.length() + " · " + command,
                    index.toLong(), steps.length().toLong())
            )
            val stepRequest = ToolRequest(
                arguments = mapOf(
                    "action" to "run", "project" to project, "command" to command,
                    "args" to argsJson, "timeout_seconds" to timeout,
                    "input_file" to (previousFile?.absolutePath ?: "")
                ),
                onProgress = request.onProgress
            )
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
                .append(result.output.takeLast(12000)).append("\n\n")
            request.onProgress?.invoke(
                ToolProgressUpdate("Running workspace pipeline", "Completed step " + (index + 1) + " of " + steps.length(),
                    (index + 1).toLong(), steps.length().toLong())
            )
            val outputFile = File(app.cacheDir, "oreshnik-pipeline-" + UUID.randomUUID() + ".txt")
            outputFile.writeText(result.output.takeLast(48000))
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

    private fun readLogTail(file: File, maxChars: Int): String {
        if (!file.isFile) return "(no output)"
        return runCatching {
            RandomAccessFile(file, "r").use { reader ->
                val length = reader.length()
                val maxBytes = maxChars.toLong() * 4L
                val start = (length - maxBytes).coerceAtLeast(0L)
                reader.seek(start)
                val bytes = ByteArray((length - start).toInt())
                reader.readFully(bytes)
                val text = String(bytes, StandardCharsets.UTF_8).takeLast(maxChars)
                if (start > 0) "[Earlier output truncated; showing the final $maxChars characters.]\n$text" else text
            }
        }.getOrElse { "(unable to read command output: ${it.message})" }
    }

    private fun processProgressTitle(command: String, args: List<String>): String {
        val first = args.firstOrNull()?.lowercase().orEmpty()
        return when (command) {
            "jadx" -> "Decompiling APK"
            "apktool" -> if (first in setOf("b", "build")) "Rebuilding APK" else "Decoding APK"
            "baksmali" -> "Disassembling DEX bytecode"
            "smali" -> "Assembling DEX bytecode"
            "dexdump" -> "Analyzing DEX bytecode"
            "7zz" -> if (first == "a") "Compressing files" else "Extracting archive"
            "zip" -> "Compressing files"
            "unzip", "tar", "cpio", "funzip" -> "Extracting archive"
            "xz", "zstd" -> if (args.any { it in setOf("-d", "--decompress") }) "Decompressing data" else "Compressing data"
            "d8" -> "Converting bytecode to DEX"
            "r8" -> "Optimizing and shrinking DEX"
            "aapt", "aapt2", "aidl" -> "Building Android resources"
            "zipalign", "split-select", "apksigner" -> "Packaging Android application"
            "kotlinc", "kotlin", "javac", "clang", "clang++", "ld.lld", "llvm-ar", "make", "cmake", "ninja" -> "Compiling project"
            "gradle" -> "Building project"
            "curl", "wget" -> "Downloading files"
            "rsync" -> "Synchronizing files"
            else -> "Running " + command
        }
    }

    private fun processProgressDetail(command: String, args: List<String>, output: String): String {
        val lower = output.lowercase()
        return when (command) {
            "jadx" -> when {
                lower.contains("save") || lower.contains("writing") -> "Writing decompiled source and resources…"
                lower.contains("process") || lower.contains("class") -> "Analyzing bytecode and application resources…"
                else -> "Loading APK and preparing decompilation…"
            }
            "apktool" -> if (args.firstOrNull()?.lowercase() in setOf("b", "build")) {
                "Rebuilding decoded resources and manifest…"
            } else "Decoding application resources and manifest…"
            "baksmali" -> "Disassembling classes into Smali source…"
            "smali" -> "Assembling Smali source into DEX…"
            "dexdump" -> "Inspecting methods, classes and DEX metadata…"
            "ffmpeg" -> "Processing video/audio with FFmpeg…"
            "ffprobe" -> "Inspecting media streams and metadata…"
            "7zz" -> if (args.firstOrNull()?.lowercase() == "a") "Compressing selected workspace files…" else "Extracting archive entries…"
            "zip" -> "Compressing workspace files…"
            "unzip", "tar", "cpio", "funzip" -> "Extracting archive entries…"
            "xz", "zstd" -> if (args.any { it in setOf("-d", "--decompress") }) "Decompressing data…" else "Compressing data…"
            "d8" -> "Converting Java bytecode to Android DEX…"
            "r8" -> "Optimizing DEX bytecode and shrinking resources…"
            "aapt", "aapt2" -> "Compiling and linking Android resources…"
            "aidl" -> "Generating Android interface sources…"
            "zipalign" -> "Aligning APK entries…"
            "apksigner" -> "Signing and verifying the APK…"
            "split-select" -> "Selecting compatible APK splits…"
            "kotlinc", "kotlin", "javac", "clang", "clang++", "ld.lld", "llvm-ar", "make", "cmake", "ninja" -> "Compiling and linking source files…"
            "gradle" -> "Executing Gradle project tasks…"
            "curl", "wget" -> "Downloading remote file data…"
            "rsync" -> "Copying and verifying changed files…"
            else -> "Process is active · collecting progress updates…"
        }
    }

    private fun categoryForCommand(command: String): String? = when (command) {
        "gdb", "gdbserver", "ltrace", "pmap", "pagemon", "pgrep", "ps", "top", "procs", "pstree", "btop", "nmon", "htop", "strace", "bpftool",
        "proc-maps", "proc-smaps", "proc-status" -> "memory_debug"
        "apktool", "jadx", "dexdump", "baksmali", "smali", "file", "xxd", "bvi", "bmore" -> "apk_reverse"
        "ngrep", "ncat", "socat", "dig", "dog", "curl", "wget", "openssl", "stunnel", "ssh", "sftp", "scp", "ftp", "smb2-ls", "smb2-cp", "darkhttpd" -> "network"
        "r2", "radare2", "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider",
        "frida-server" -> "apk_reverse"
        "remote-tool" -> "security_audit"
        "nuclei", "sqlmap", "nikto", "gobuster", "ffuf", "dirsearch", "httpx", "wafw00f", "subfinder", "commix", "xsstrike" -> "security_audit"
        "sqlite3", "rsync", "cpio", "dua", "dust", "eza", "xcp", "find", "fd", "fuser", "xz", "zstd", "funzip", "tar", "zip", "unzip", "7zz" -> "storage"
        "java", "javac", "aapt", "aapt2", "aidl", "zipalign", "split-select", "apksigner", "d8", "r8",
        "clang", "clang++", "ld.lld", "llvm-ar", "llvm-ranlib", "llvm-strip", "llvm-objcopy", "llvm-objdump",
        "llvm-readelf", "llvm-nm", "llvm-size", "llvm-strings", "llvm-symbolizer", "llvm-as", "llvm-dis", "llvm-link" -> "developer"
        "python", "python3", "pip", "pip3", "php", "composer", "node", "npm", "npx", "kotlinc", "kotlin", "gradle", "git", "make", "cmake", "ninja", "bash", "jq", "rg", "grep", "gawk", "bat", "bc", "nano", "vim", "tmux", "busybox" -> "developer"
        else -> "developer"
    }

    companion object {
        private val GIT_RUNTIME_MUTEX = Mutex()
        private val PHP_RUNTIME_MUTEX = Mutex()
        // Python and pip share Chaquopy's process-global interpreter state and must serialize.
        private val PYTHON_RUNTIME_MUTEX = Mutex()
        /** Shared across tool instances so preview status/stop and duplicate starts see one registry. */
        private val localPreviewServers = ConcurrentHashMap<String, LocalWebPreviewServer>()
        private val PREVIEW_SERVER_LOCK = Any()

        private const val SDK_ROOT_CACHE_TTL_MS = 2500L
        private const val RUNTIME_COMMAND_CACHE_TTL_MS = 1500L
        private const val MAX_PROCESS_LOG_BYTES = 8L * 1024L * 1024L
        private const val MAX_PROGRESS_READ_BYTES = 256L * 1024L

        internal fun isReservedCommandName(name: String): Boolean {
            val normalized = name.trim().lowercase()
            return normalized in COMMANDS || normalized in setOf(
                "sh", "zsh", "env", "su", "sudo", "toybox", "busybox",
                "sed", "awk", "xargs", "chmod", "chown", "cp", "mv", "rm", "mkdir",
                "cat", "ls", "pwd", "touch", "grep", "find", "tar", "zip", "unzip",
                "workspace_command", "workspace_command_run", "workspace_command_pipeline",
                "workspace_preview_control", "workspace_tool_install", "agent_swarm",
                "root_shell", "device_use", "browser_use"
            )
        }
        private val COMMANDS = listOf("remote-tool", "kotlinc", "kotlin", "proc-maps", "proc-smaps", "proc-status", "java", "jadx", "apktool", "binsider", "smali", "baksmali", "dexdump", "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf", "sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike", "aapt", "aapt2", "aidl", "zipalign", "split-select", "javac", "apksigner", "d8", "r8", "clang", "clang++", "ld.lld", "llvm-ar", "llvm-ranlib", "llvm-strip", "llvm-objcopy", "llvm-objdump", "llvm-readelf", "llvm-nm", "llvm-size", "llvm-strings", "llvm-symbolizer", "llvm-as", "llvm-dis", "llvm-link", "python", "python3", "pip", "pip3", "php", "composer", "node", "npm", "npx", "gradle", "r2", "radare2", "grep", "ssh", "sftp", "ftp", "curl", "smb2-ls", "smb2-cp", "scp", "7zz", "bash", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "file", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool", "git", "wget", "tar", "zip", "unzip", "sqlite3", "jq", "make", "cmake", "ninja", "busybox", "ffmpeg", "ffprobe")
        private val ANDROID_SDK_NATIVE_COMMANDS = setOf("aapt", "aapt2", "aidl", "zipalign", "split-select", "javac")
        private val NDK_TOOLCHAIN_COMMANDS = setOf(
            "clang", "clang++", "ld.lld", "llvm-ar", "llvm-ranlib", "llvm-strip", "llvm-objcopy",
            "llvm-objdump", "llvm-readelf", "llvm-nm", "llvm-size", "llvm-strings", "llvm-symbolizer",
            "llvm-as", "llvm-dis", "llvm-link"
        )
        private val RIZIN_COMMAND_ALIASES = setOf("rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax")
        private val EMBEDDED_PYTHON_COMMANDS = setOf("python", "python3", "pip", "pip3")
        private val PROCESS_INSPECTION_COMMANDS = setOf("proc-maps", "proc-smaps", "proc-status")
        private val JAVA_LAUNCHER_COMMANDS = setOf("java", "jadx", "apktool", "smali", "baksmali", "dexdump", "kotlinc", "kotlin", "apksigner", "d8", "r8")
        private val PYTHON_SECURITY_TOOLS = setOf("sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike")
        private val SECURITY_NETWORK_TOOLS = setOf("nuclei", "httpx", "subfinder", "gobuster", "ffuf")
        private val HEADLESS_BUNDLE_COMMANDS = setOf(
            "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax",
            "frida-server", "binsider", "smali", "baksmali", "dexdump",
            "nuclei", "httpx", "subfinder", "gobuster", "ffuf",
            "sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike"
        )
        private val BUNDLED_RUNTIME_COMMANDS = setOf("remote-tool", "kotlinc", "kotlin", "java", "jadx", "apktool", "binsider", "smali", "baksmali", "dexdump", "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf", "sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike", "node", "npm", "npx", "r2", "radare2", "php", "composer", "ssh", "sftp", "scp", "ftp", "curl", "smb2-ls", "smb2-cp", "7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool", "clang", "clang++", "ld.lld", "llvm-ar", "llvm-ranlib", "llvm-strip", "llvm-objcopy",
            "llvm-objdump", "llvm-readelf", "llvm-nm", "llvm-size", "llvm-strings", "llvm-symbolizer",
            "llvm-as", "llvm-dis", "llvm-link", "ffmpeg", "ffprobe")
        private const val MAX_OUTPUT = 64000
    }
}
