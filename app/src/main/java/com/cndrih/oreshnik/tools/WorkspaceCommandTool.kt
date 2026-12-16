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
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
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
        val resolved = runtimeCommands()
        val bundledCommands = COMMANDS.filter { command ->
            isCommandCategoryEnabled(command) && when {
                command in PROCESS_INSPECTION_COMMANDS -> true
                command == "remote-tool" -> isCategoryEnabled("network") && resolved["ssh"] != null
                command == "git" -> true
                command == "python" || command == "python3" -> true
                command == "pip" || command == "pip3" -> isEmbeddedPipAvailable()
                command == "php" -> isEmbeddedPhpAvailable()
                command == "composer" -> isEmbeddedComposerAvailable()
                command in PYTHON_SECURITY_TOOLS -> isHeadlessToolAvailable(command)
                command in HEADLESS_BUNDLE_COMMANDS -> hasSecurityToolsAsset()
                command == "grep" || command == "file" -> true
                else -> resolved[command] != null
            }
        }
        return (bundledCommands + installedTools.listCommandNames().filter(::isCommandCategoryEnabled)).distinct().sorted()
    }

    fun capabilityReport(): String = buildString {
        appendLine("Commands callable through Oreshnik on this device (standalone, built-in and embedded adapters):")
        appendLine(availableCommands().joinToString(", ").ifBlank { "No external commands are currently available." })
        appendLine()
        appendLine("Embedded Python: python/python3 run through Chaquopy inside Oreshnik. They are not standalone shell/PATH executables; call them directly with workspace_command_run, not from bash/nohup child processes. pip/pip3 are exposed only when the bundled pip module is present; they are also direct-tool only.")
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
        val bundled = mutableListOf("CPython 3.13 · embedded Chaquopy runner (not a standalone shell executable)", "Git · Eclipse JGit 7.8.1 · embedded", "grep · built-in", "file inspection · built-in")
        if (isEmbeddedPipAvailable()) bundled += "pip · embedded Chaquopy adapter (direct tool only)"
        if (isEmbeddedPhpAvailable()) bundled += "PHP 8.4 · embedded in Oreshnik (direct tool only)"
        else bundled += "PHP unavailable · bundled php.ini/libphp.so/JNI runtime not complete for this install"
        if (isEmbeddedComposerAvailable()) bundled += "Composer 2.11.3 · embedded PHP source adapter (direct tool only)"
        else bundled += "Composer unavailable · check Composer entrypoint/autoloader and embedded PHP runtime"
        if ("node" in available) bundled += "Node.js · bundled"
        if ("npm" in available) bundled += "npm/npx · bundled"
        if ("clang" in available && "clang++" in available) bundled += "Android/Bionic Clang 21.1.8 + LLVM tools · ARM64 · NDK r30 sysroot"
        if ("ssh" in available && "sftp" in available && "scp" in available) bundled += "SSH/SFTP/SCP · bundled"
        if ("curl" in available) bundled += "FTP/FTPS via curl · bundled"
        if ("smb2-ls" in available && "smb2-cp" in available) bundled += "SMB2/3 · bundled"
        val mediaFfmpeg = File(app.applicationInfo.nativeLibraryDir, "libexec_media_ffmpeg.so")
        val mediaFfprobe = File(app.applicationInfo.nativeLibraryDir, "libexec_media_ffprobe.so")
        if (mediaFfmpeg.canExecute() && mediaFfprobe.canExecute()) {
            bundled += "FFmpeg 9.1 + FFprobe 9.1 · Android/Bionic · local video/audio conversion and probing"
        }
        if (isRadare2Available()) bundled += "Radare2 6.2.6 + r2ghidra/r2dec · bundled"
        if (isHeadlessToolAvailable("rizin")) bundled += "Rizin · Android ARM64"
        if (isHeadlessToolAvailable("binsider")) bundled += "Binsider headless static-analysis bridge · Rizin"
        if (isHeadlessToolAvailable("frida-server")) bundled += "Frida server · Android ARM64 (root required)"
        if (isHeadlessToolAvailable("smali") && isHeadlessToolAvailable("baksmali")) bundled += "Smali/Baksmali · Java CLI"
        val goTools = listOf("nuclei", "httpx", "subfinder", "gobuster", "ffuf").filter { isHeadlessToolAvailable(it) }
        if (goTools.isNotEmpty()) bundled += "Go security/recon · " + goTools.joinToString(", ")
        val pythonTools = listOf("sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike").filter { isHeadlessToolAvailable(it) }
        if (pythonTools.isNotEmpty()) bundled += "Python security tools · " + pythonTools.joinToString(", ")
        if (File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so").canExecute()) bundled += "OpenJDK 21 · Android/Bionic"
        if (File(kotlinHome, "lib/kotlin-compiler.jar").isFile) bundled += "Kotlin CLI 2.4.21 · compiler and runner"
        if ("gradle" in available) bundled += "Gradle CLI · installed"
        if ("jadx" in available && "apktool" in available) bundled += "JADX 1.5.7 + Apktool 3.0.3 · Java CLI ready"
        findAndroidSdkRoot()?.let { sdk ->
            bundled += "Android SDK API 35/36 + Build Tools 36.0.0 · Android/Bionic"
            if (File(sdk, "build-tools/36.0.0/lib/apksigner.jar").isFile) bundled += "apksigner · Java CLI"
            if (File(sdk, "build-tools/36.0.0/lib/d8.jar").isFile) bundled += "D8/R8 · Java CLI"
            if (File(sdk, "build-tools/36.0.0/lib/ecj.jar").isFile) bundled += "ECJ 3.46.100 · Java compiler"
        }
        val extras = listOf("7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "aapt2", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool").filter { it in available }
        if (extras.isNotEmpty()) bundled += "Bionic CLI · " + extras.joinToString(", ")
        return bundled.distinct().joinToString(" · ")
    }

    private fun unavailableRuntimeDescription(command: String): String = when (command) {
        in EMBEDDED_PYTHON_COMMANDS ->
            "embedded Chaquopy runtime; invoke directly through workspace_command_run (not a child-shell executable)"
        "php" -> if (isEmbeddedPhpAvailable()) "embedded PHP 8.4 adapter; invoke directly through workspace_command_run (not a child-shell executable)" else "embedded PHP native runtime or configuration is missing"
        "composer" -> if (isEmbeddedComposerAvailable()) "embedded Composer PHP source; invoke directly through workspace_command_run (not a child-shell executable)" else "Composer source/autoloader or embedded PHP runtime is missing"
        "git" -> "embedded Eclipse JGit; invoke directly through workspace_command_run"
        "grep", "file" -> "built-in workspace command; invoke directly through workspace_command_run"
        else -> "not installed or not executable for this device ABI"
    }

    fun runtimeDetails(): String = runtimeCommands().entries.joinToString("\n") { entry ->
        entry.key + ": " + (entry.value?.absolutePath ?: unavailableRuntimeDescription(entry.key))
    } + "\nGit: embedded Eclipse JGit 7.8.1 (pure Java; HTTPS and local repositories)" +
        "\nPython: CPython 3.13 via embedded Chaquopy API; direct Oreshnik tool only, not available as child-shell python3" +
        "\nPip: " + (if (isEmbeddedPipAvailable()) "25.3 bundled in the app-private Chaquopy package path; direct Oreshnik tool only" else "not bundled; python -m pip and pip/pip3 are unavailable") +
        "\nRadare2: " + (if (isRadare2Available()) "6.2.6 with r2ghidra/r2dec plugins and libr_main.so verified" else "not installed or missing required libr_main.so runtime library") +
        "\nRizin: " + (if (isHeadlessToolAvailable("rizin")) "Android ARM64 portable CLI" else "not installed") +
        "\nFrida: " + (if (isHeadlessToolAvailable("frida-server")) "Android ARM64 server bundled; root required; local Frida client not bundled" else "not installed") +
        "\nSmali/Baksmali: " + (if (isHeadlessToolAvailable("smali") && isHeadlessToolAvailable("baksmali")) "3.0.10 headless Java CLI" else "not installed") +
        "\nGo scanners: " + listOf("nuclei", "httpx", "subfinder", "gobuster", "ffuf").filter { isHeadlessToolAvailable(it) }.joinToString(", ") +
        "\nPython scanners: " + listOf("sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike").filter { isHeadlessToolAvailable(it) }.joinToString(", ") +
        "\nSecurity target scope: " + authorizedSecurityTargets().joinToString(", ").ifBlank { "not configured" } +
        "\nJava: " + (if (File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so").canExecute()) "OpenJDK 21 Android/Bionic (APK-extracted launcher)" else "not installed") +
        "\nKotlin CLI: " + (if (File(kotlinHome, "lib/kotlin-compiler.jar").isFile) "2.4.21 compiler and runner (standalone distribution)" else "not installed") +
        "\nAndroid SDK: " + (findAndroidSdkRoot()?.let { it.absolutePath + " · API 35/36 · Build Tools 36.0.0 · Android/Bionic" } ?: "not installed; install from Settings > Android build environment") +
        "\nAndroid Java compiler: Eclipse ECJ 3.46.100 via Android/Bionic launcher" +
        "\nAndroid ARM64 C/C++: " + (if ("clang" in availableCommands()) "Clang 21.1.8 + LLVM binutils with NDK r30 sysroot (direct compiler tools); Gradle externalNativeBuild/CMake integration remains CI-only." else "Clang toolchain not installed for this ABI; use desktop CI.") +
        "\nGradle externalNativeBuild/ndk-build: desktop CI only" +
        "\nJADX/Apktool: " + (if (File(runtimeRoot, "decompilers/jadx/bin/jadx").isFile && File(runtimeRoot, "decompilers/apktool/apktool_3.0.3.jar").isFile && File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so").canExecute()) "JADX 1.5.7 CLI + Apktool 3.0.3 CLI ready" else "not installed") +
        "\nOptional ARM64 tools verified (cross-checked against current command resolution): " + verifiedOptionalArm64Tools().joinToString(", ").ifBlank { "none" } +
        "\nOptional ARM64 tools listed but not currently executable: " + unavailableOptionalArm64Tools().joinToString(", ").ifBlank { "none" } +
        "\nOptional ARM64 tools skipped: " + File(runtimeRoot, "network/skipped-tools.txt").takeIf { it.isFile }?.readText()?.trim().orEmpty().ifBlank { "none" } +
        "\nFile inspection: built-in (magic signatures; project-confined paths)" +
        "\nPHP: " + (if (isEmbeddedPhpAvailable()) "embedded PHP 8.4 runtime verified (Android API 28+)" else "unavailable: PHP config/native PHP library/JNI runtime missing") +
        "\nComposer: " + (if (isEmbeddedComposerAvailable()) "Composer 2.11.3 PHP source entrypoint + autoloader verified; invoke as workspace_command_run command=composer (not via shell PATH)" else "unavailable: missing Composer source/autoloader or embedded PHP runtime") +
        "\nNode.js/npm: " + (if (File(app.applicationInfo.nativeLibraryDir, "libnode_exec.so").isFile) "Node.js 26.13.1 for Android ARM by Towartz (ARM64; APK-extracted)" else "not bundled for this ABI") +
        "\nSSH/SFTP/SCP: " + (if (File(runtimeRoot, "network/bin/ssh").isFile) "OpenSSH Android client binaries" else "not bundled") +
        "\nFTP/FTPS: " + (if (File(runtimeRoot, "network/bin/curl").isFile) "curl FTP/FTPS client (use ftp:// or ftps:// URLs)" else "not bundled") +
        "\nSMB2/3: " + (if (File(runtimeRoot, "network/bin/smb2-ls").isFile && File(runtimeRoot, "network/bin/smb2-cp").isFile) "libsmb2 CLI (smb2-ls/smb2-cp)" else "not bundled") +
        "\nFFmpeg/FFprobe: " + (if (
            File(app.applicationInfo.nativeLibraryDir, "libexec_media_ffmpeg.so").canExecute() &&
            File(app.applicationInfo.nativeLibraryDir, "libexec_media_ffprobe.so").canExecute()
        ) {
            File(runtimeRoot, "media/manifest.txt").takeIf { it.isFile }?.readText()?.lineSequence()?.firstOrNull { it.startsWith("FFmpeg=") } ?: "installed"
        } else "not installed") +
        "\nAdditional Bionic utilities: " + listOf("7zz", "bash", "sqlite3", "jq", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel", "xz", "zstd", "gawk", "find", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "aapt2", "bat", "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser", "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top", "tmux", "xcp", "gdb", "gdbserver", "bpftool").filter { File(app.applicationInfo.nativeLibraryDir, "libexec_net_" + it + ".so").canExecute() }.joinToString(", ") +
        "\nThird-party runtime credits: Towartz (GPL-3.0 with additional terms), OpenSSH (BSD-style), curl (curl license), libsmb2 (LGPL-2.1; smb2-cp GPL-3.0), npm CLI (Artistic-2.0), PHPAndro (BSD-2-Clause), Composer (MIT)" +
        "\nApp runtime folder: " + runtimeRoot.absolutePath

    private fun declaredOptionalArm64Tools(): List<String> {
        val manifest = File(runtimeRoot, "network/available-tools.txt")
        if (!manifest.isFile) return emptyList()
        return manifest.readText()
            .split(Regex("[,;\\s]+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun verifiedOptionalArm64Tools(): List<String> =
        declaredOptionalArm64Tools().filter { command ->
            command in COMMANDS &&
                isCommandCategoryEnabled(command) &&
                if (command in PYTHON_SECURITY_TOOLS) {
                    isHeadlessToolAvailable(command)
                } else {
                    resolve(command)?.let { it.isFile && it.canExecute() } == true
                }
        }

    private fun unavailableOptionalArm64Tools(): List<String> {
        val verified = verifiedOptionalArm64Tools().toSet()
        return declaredOptionalArm64Tools().filterNot { it in verified }
    }

    override suspend fun execute(request: ToolRequest): ToolResult = withContext(Dispatchers.IO) {
        var process: Process? = null
        var log: File? = null
        var ndkToolchainStartedAt = 0L
        var commandForDiagnostics = ""
        try {
            workspaceAccess.syncFromSelected()
            val requestedAction = request.arguments["action"].orEmpty().trim().lowercase()
            val action = requestedAction.ifBlank {
                when {
                    request.arguments["steps"].orEmpty().trim().let { it.startsWith("[") && it != "[]" } -> "pipeline"
                    request.arguments["server_id"].orEmpty().isNotBlank() -> "preview_stop"
                    request.arguments["command"].orEmpty().isBlank() &&
                        (request.arguments["directory"].orEmpty().isNotBlank() ||
                            request.arguments["port"].orEmpty().isNotBlank()) -> "preview_start"
                    request.arguments["command"].orEmpty().isBlank() &&
                        request.arguments["args"].orEmpty().trim().let { it.isBlank() || it == "[]" } -> "preview_status"
                    else -> "run"
                }
            }
            if (requestedAction.isBlank() && action in setOf("preview_start", "preview_stop")) {
                AppFileLogger.warn(
                    "WebPreview",
                    "Recovered preview request with omitted action field: action=$action"
                )
            }
            if (action == "capabilities") {
                WorkspaceRuntimeInstaller(app).installBundled { name, done, total, eta ->
                    request.onProgress?.invoke(
                        ToolProgressUpdate(
                            "Extracting workspace runtimes", name.substringAfterLast('/'),
                            done.toLong(), total.toLong(), eta, newOperation = done <= 1
                        )
                    )
                }
                invalidateRuntimeCommandCache()
                return@withContext ToolResult(true, capabilityReport())
            }
            if (action == "pipeline") return@withContext executePipeline(request)
            if (action in setOf("preview_start", "preview_status", "preview_stop")) {
                return@withContext executeLocalPreviewAction(request, action)
            }
            require(action == "run") { "Supported actions: capabilities, run, pipeline, preview_start, preview_status, preview_stop" }
            val rawArgs = request.arguments["args"].orEmpty()
            var args = if (rawArgs.trimStart().startsWith("[")) {
                val array = JSONArray(rawArgs)
                (0 until array.length()).map { array.getString(it) }
            } else rawArgs.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            var requestedCommand = request.arguments["command"].orEmpty().trim()
            if (requestedCommand.isBlank()) {
                // Older model tool calls sometimes put the command name in args[0] and omit
                // the explicit command property. Recover only when args[0] exactly matches
                // an installed command; otherwise fail safely with a clear schema example.
                val legacyCommand = args.firstOrNull()?.trim()?.lowercase().orEmpty()
                if (legacyCommand in COMMANDS) {
                    requestedCommand = legacyCommand
                    args = args.drop(1)
                    AppFileLogger.warn(
                        "WorkspaceCommand",
                        "Recovered action=run request with omitted command property; command=$legacyCommand was moved from args[0]."
                    )
                } else {
                    // Older provider/model combinations may select the retired workspace_command
                    // action=run schema and send only grep/ripgrep flags, a pattern and a path.
                    // Recover only this read-only search shape; never guess mutating commands.
                    val inferredSearchCommand = LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
                        args,
                        availableCommands().toSet()
                    )
                    if (inferredSearchCommand != null) {
                        requestedCommand = inferredSearchCommand
                        AppFileLogger.warn(
                            "WorkspaceCommand",
                            "Recovered legacy action=run search request with omitted executable; inferred=$inferredSearchCommand"
                        )
                    } else {
                        return@withContext ToolResult(
                            false,
                            "This legacy workspace_command(action=run) request omitted its executable, so it was not run. Do not repeat the same call. Use workspace_command_run with command and args as separate fields, for example command=rg and args=[\"-n\",\"shadow\",\"resources/views/home.blade.php\"], project=chat-app. The workspace_command tool is for capabilities and preview lifecycle only.",
                            "missing_command"
                        )
                    }
                }
            }
            val command = requestedCommand.lowercase()
            commandForDiagnostics = command
            val installedExecutable = installedTools.resolve(command)
            if (command !in COMMANDS && installedExecutable == null) {
                return@withContext ToolResult(false, "Unsupported command '$command'. Allowed: " +
                    (COMMANDS + installedTools.listCommandNames()).distinct().joinToString(), "unsupported_command")
            }
            val category = categoryForCommand(command)
            require(category == null || isCategoryEnabled(category)) {
                "The " + category + " tool category is disabled. Enable it in Settings > Tool categories."
            }
            val relative = request.arguments["project"].orEmpty().trim()
                .ifBlank { request.arguments["directory"].orEmpty().trim() }
            val root = workspace.canonicalFile
            val project = if (relative.isBlank() || relative == ".") root else File(root, relative).canonicalFile
            require(project.path == root.path || project.path.startsWith(root.path + File.separator)) { "Project path escapes the private workspace" }
            require(project.isDirectory) { "Project directory does not exist: " + relative }
            WorkspaceCommandOutputPathPolicy.rejectionReason(command, args, root, project)?.let { reason ->
                return@withContext ToolResult(false, reason, "workspace_output_outside_root")
            }

            if (command in BUNDLED_RUNTIME_COMMANDS) {
                WorkspaceRuntimeInstaller(app).installBundled { name, done, total, eta ->
                    request.onProgress?.invoke(
                        ToolProgressUpdate(
                            "Extracting workspace runtimes", name.substringAfterLast('/'),
                            done.toLong(), total.toLong(), eta, newOperation = done <= 1
                        )
                    )
                }
                invalidateRuntimeCommandCache()
            }
            if (command == "find" && args.isNotEmpty() && !args.first().startsWith("-")) {
                val basePath = runCatching { File(args.first()).canonicalPath }.getOrNull()
                val sharedRoot = runCatching { File("/storage/emulated/0").canonicalPath }.getOrDefault("/storage/emulated/0")
                val protectedDirectories = listOf(
                    "$sharedRoot/Android/data",
                    "$sharedRoot/Android/obb"
                )
                if (basePath != null && protectedDirectories.any {
                    basePath == it || basePath.startsWith(it + File.separator)
                }) {
                    return@withContext ToolResult(
                        false,
                        "Android restricts recursive access to Android/data and Android/obb. Search Download, Documents, DCIM, Pictures, Movies or Music instead, or ask the user to select a specific document through Android's file picker.",
                        "scoped_storage_restricted"
                    )
                }
                if (basePath == sharedRoot || basePath == "$sharedRoot/Android") {
                    // Keep global find options (for example -maxdepth) before the prune expression.
                    var expressionStart = 1
                    while (expressionStart < args.size) {
                        when (args[expressionStart]) {
                            "-maxdepth", "-mindepth", "-regextype", "-daystart" -> expressionStart =
                                (expressionStart + 2).coerceAtMost(args.size)
                            "-depth", "-follow", "-mount", "-xdev", "-noleaf", "-ignore_readdir_race",
                            "-warn", "-nowarn" -> expressionStart++
                            else -> break
                        }
                    }
                    val prunePaths = if (basePath == sharedRoot) protectedDirectories else protectedDirectories
                    val pruneExpression = listOf(
                        "(", "-path", prunePaths[0], "-o", "-path", prunePaths[1], ")", "-prune", "-o"
                    )
                    args = args.take(expressionStart) + pruneExpression + args.drop(expressionStart)
                    AppFileLogger.info("WorkspaceCommand", "Pruned Android/data and Android/obb from recursive shared-storage find.")
                }
            }
            if (command == "jadx" && !WorkspaceCommandArgumentPolicy.isJadxInformationalInvocation(args)) {
                val supportedInputExtensions = setOf("apk", "dex", "aar", "aab", "jar", "zip", "class", "apkm", "xapk")
                fun inputFile(argument: String): File? {
                    if (argument.startsWith("-")) return null
                    val candidate = runCatching {
                        val raw = File(argument)
                        (if (raw.isAbsolute) raw else File(project, argument)).canonicalFile
                    }.getOrNull() ?: return null
                    return candidate.takeIf {
                        it.isFile &&
                            it.extension.lowercase() in supportedInputExtensions &&
                            (it.path == project.canonicalPath || it.path.startsWith(project.canonicalPath + File.separator))
                    }
                }
                val suppliedInput = args.firstNotNullOfOrNull(::inputFile)
                if (suppliedInput == null) {
                    val namedInputs = args.filter { it.substringAfterLast('.', "").lowercase() in supportedInputExtensions }
                    if (namedInputs.isNotEmpty()) {
                        return@withContext ToolResult(
                            false,
                            "The JADX input path does not exist inside the selected project: ${namedInputs.first()}. Use a workspace-relative APK/Dex/JAR/AAB path and read the project file list first.",
                            "invalid_input_file"
                        )
                    }
                    val discovered = findJadxInputs(project)
                    when (discovered.size) {
                        0 -> return@withContext ToolResult(
                            false,
                            "JADX requires an input APK, Dex, AAR, AAB, JAR or ZIP file. No supported input was found in this project. Attach/export the APK into the selected workspace, then call command=jadx with args=[\"-d\",\"decompiled\",\"your-app.apk\"].",
                            "missing_input_file"
                        )
                        1 -> {
                            args = args + discovered.single().absolutePath
                            AppFileLogger.info("WorkspaceCommand", "JADX selected the only supported project input: ${discovered.single().relativeTo(project).path}")
                        }
                        else -> return@withContext ToolResult(
                            false,
                            "JADX needs an explicit input because ${discovered.size} candidate files exist: ${discovered.take(8).joinToString { it.relativeTo(project).path }}. Choose the intended file in args, for example args=[\"-d\",\"decompiled\",\"app.apk\"].",
                            "ambiguous_input_file"
                        )
                    }
                }
            }
            val timeout = request.arguments["timeout_seconds"]?.toLongOrNull()?.coerceIn(1, 600) ?: 300L
            if (command == "bash") {
                val shellText = args.joinToString(" ")
                val gitInvocation = Regex(
                    "\\bgit\\s+(init|clone|status|add|commit|log|branch|checkout|switch|diff|remote|fetch|pull|push|config|reset|rm|tag|rev-parse|show)\\b",
                    RegexOption.IGNORE_CASE
                ).containsMatchIn(shellText)
                if (gitInvocation) {
                    return@withContext ToolResult(
                        false,
                        "Git is embedded in Oreshnik and cannot be launched from bash. Call workspace_command with action=run, command=git, and pass the Git subcommand as the first args item (for example args=[\"status\"]).",
                        "embedded_git_direct_only"
                    )
                }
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
                val server = File(runtimeRoot, "security-tools/bin/frida-server").canonicalPath
                require(File(server).isFile) { "Frida server binary is not installed." }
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
                if (!WorkspaceSecurityTargetPolicy.isInformationalInvocation(command, args)) {
                    validateAuthorizedSecurityTarget(command, args)
                }
                workspaceAccess.markLocalChangesPending()
                val result = runBundledPythonTool(command, project, args, timeout)
                workspaceAccess.syncToSelected()
                return@withContext result
            }
            if (command in SECURITY_NETWORK_TOOLS &&
                !WorkspaceSecurityTargetPolicy.isInformationalInvocation(command, args)) {
                validateAuthorizedSecurityTarget(command, args)
            }
            if (command in EMBEDDED_PYTHON_COMMANDS) {
                workspaceAccess.markLocalChangesPending()
                val result = runEmbeddedPython(command, project, args, timeout, request.arguments["stdin"].orEmpty())
                workspaceAccess.syncToSelected()
                return@withContext result
            }
            if (command == "php" || command == "composer") {
                workspaceAccess.markLocalChangesPending()
                val result = runEmbeddedPhp(command, project, args, timeout)
                workspaceAccess.syncToSelected()
                return@withContext result
            }
            if (command == "git") {
                return@withContext runEmbeddedGit(project, args)
            }
            WorkspaceCommandArgumentPolicy.missingSmaliSubcommand(command, args)?.let { message ->
                return@withContext ToolResult(false, message, "subcommand_required")
            }
            val javaExecutable = File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so")
            val executable = when {
                WorkspaceCommandArgumentPolicy.shouldUseHtopForBatchTop(command, args) -> resolve("htop")
                command in JAVA_LAUNCHER_COMMANDS -> javaExecutable.takeIf { it.isFile && it.canExecute() }
                else -> resolve(command)
            }
            if (executable == null) {
                AppFileLogger.warn("WorkspaceCommand", "Requested runtime command is unavailable: command=$command action=$action appAbi=${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
                return@withContext ToolResult(
                    false,
                    command + " is not installed or unavailable on this device. Call workspace_preview_control with action=capabilities to inspect installed runtimes and setup options.",
                    "runtime_missing"
                )
            }
            var commandArgs = when (command) {
                "kotlinc" -> listOf("-Djava.awt.headless=true", "-Duser.home=${home.absolutePath}", "-Djava.io.tmpdir=${app.cacheDir.absolutePath}", "-Djansi.passthrough=true", "-Djansi.mode=strip", "-Xmx1536m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(kotlinHome, "lib/*").absolutePath,
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler") + args
                "kotlin" -> listOf("-Djava.awt.headless=true", "-Dkotlin.home=${kotlinHome.absolutePath}", "-Duser.home=${home.absolutePath}", "-Djava.io.tmpdir=${app.cacheDir.absolutePath}", "-Djansi.passthrough=true", "-Djansi.mode=strip", "-Xmx1024m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(kotlinHome, "lib/*").absolutePath,
                    "org.jetbrains.kotlin.runner.Main") + args
                "java" -> listOf("-Djava.awt.headless=true", "-Duser.home=${home.absolutePath}", "-Djava.io.tmpdir=${app.cacheDir.absolutePath}") + args
                "npm" -> listOf(File(runtimeRoot, "node/lib/node_modules/npm/bin/npm-cli.js").absolutePath) + args
                "npx" -> listOf(File(runtimeRoot, "node/lib/node_modules/npm/bin/npx-cli.js").absolutePath) + args
                "jadx" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(runtimeRoot, "decompilers/jadx/lib/*").absolutePath,
                    "jadx.cli.JadxCLI") + args
                "apktool" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-jar", File(runtimeRoot, "decompilers/apktool/apktool_3.0.3.jar").absolutePath) + args
                "apksigner" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(findAndroidSdkRoot()!!, "build-tools/36.0.0/lib/apksigner.jar").absolutePath,
                    "com.android.apksigner.ApkSignerTool") + args
                "d8" -> listOf("-Djava.awt.headless=true", "-Xmx1024m", "-XX:ActiveProcessorCount=4",
                    "-cp", File(findAndroidSdkRoot()!!, "build-tools/36.0.0/lib/d8.jar").absolutePath,
                    "com.android.tools.r8.D8") + args
                "r8" -> {
                    val sdk = findAndroidSdkRoot()!!
                    val jar = File(sdk, "build-tools/36.0.0/lib/r8.jar").takeIf { it.isFile }
                        ?: File(sdk, "build-tools/36.0.0/lib/d8.jar")
                    listOf("-Djava.awt.headless=true", "-Xmx1024m", "-XX:ActiveProcessorCount=4",
                        "-cp", jar.absolutePath, "com.android.tools.r8.R8") + args
                }
                "clang" -> androidClangArguments(command) + args
                "clang++" -> androidClangArguments(command) + listOf("-stdlib=libc++") + args
                "smali" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-jar", File(runtimeRoot, "security-tools/reverse/smali.jar").absolutePath) + args
                "baksmali" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-jar", File(runtimeRoot, "security-tools/reverse/baksmali.jar").absolutePath) + args
                "dexdump" -> listOf("-Djava.awt.headless=true", "-Xmx512m", "-XX:ActiveProcessorCount=4",
                    "-jar", File(runtimeRoot, "security-tools/reverse/baksmali.jar").absolutePath, "dump") + args
                "binsider" -> listOf("-q", "-c", "iI; iS; iE; izz") + args
                else -> args
            }
            if (WorkspaceCommandArgumentPolicy.shouldUseHtopForBatchTop(command, args)) {
                commandArgs = WorkspaceCommandArgumentPolicy.htopBatchArguments(args)
            }
            if (command == "dig") {
                commandArgs = WorkspaceDnsResolver.withSystemResolver(commandArgs, activeNetworkDnsServers())
            }
            // Arbitrary external commands may write anywhere inside the selected project.
            // Mark first so launch failures, cancellation and timeouts cannot allow a later pull
            // to replace an unpushed mirror with stale SAF contents.
            workspaceAccess.markLocalChangesPending()
            log = File(app.cacheDir, "workspace-command-" + UUID.randomUUID() + ".log")
            val path = listOf(
                nativeCommandPath().path,
                // PHP and Composer are embedded adapters and deliberately are not exposed as child-shell binaries.
                javaHome.resolve("bin").path, File(runtimeRoot, "node/bin").path,
                File(app.applicationInfo.nativeLibraryDir).path,
                File(runtimeRoot, "network/bin").path,
                File(runtimeRoot, "media/bin").path,
                File(kotlinHome, "bin").path,
                File(app.filesDir, "radare2/bin").path, File(runtimeRoot, "security-tools/bin").path, File(runtimeRoot, "security-tools/rizin/bin").path,
                File(project, "node_modules/.bin").path, File(project, "vendor/bin").path,
                installedTools.executableDirectories().map { it.absolutePath }.joinToString(File.pathSeparator),
                System.getenv("PATH").orEmpty()
            ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
            ndkToolchainStartedAt = android.os.SystemClock.elapsedRealtime()
            if (command in NDK_TOOLCHAIN_COMMANDS) {
                AppFileLogger.functionEvent("NdkToolchain", "execute", "START",
                    "command=$command argumentCount=${args.size} timeoutSeconds=$timeout")
            }
            val progressTitle = processProgressTitle(command, args)
            request.onProgress?.invoke(ToolProgressUpdate(progressTitle, "Starting " + command + "…", newOperation = true))
            val logFile = log ?: File(app.cacheDir, "workspace-command-" + UUID.randomUUID() + ".log").also { log = it }
            logFile.parentFile?.mkdirs()
            check(logFile.createNewFile()) { "Unable to create the workspace command output log." }
            process = ProcessBuilder(listOf(executable.absolutePath) + commandArgs)
                .directory(project)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = if (command == "r2" || command == "radare2") File(app.filesDir, "radare2").absolutePath else home.absolutePath
                    environment()["TMPDIR"] = app.cacheDir.absolutePath
                    environment()["PATH"] = path
                    // Child commands launched from bash/npm/build scripts need the same verified
                    // bundled JDK and Node executables as direct workspace_command invocations.
                    if (File(javaHome, "bin/java").exists()) {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["JDK_HOME"] = javaHome.absolutePath
                    }
                    if (command in NDK_TOOLCHAIN_COMMANDS) {
                        val ndkRoot = File(runtimeRoot, "ndk")
                        environment()["ORESHNIK_NDK_HOME"] = ndkRoot.absolutePath
                        environment()["ANDROID_SYSROOT"] = File(ndkRoot, "sysroot").absolutePath
                        environment()["ANDROID_API_LEVEL"] = "26"
                    }
                    if (command in JAVA_LAUNCHER_COMMANDS || command == "gradle" || command == "javac") {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        if (command == "javac") environment()["ANDROID_HOME"] =
                            findAndroidSdkRoot()?.absolutePath.orEmpty()
                    }
                    if (command in setOf("rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider")) {
                        environment()["RZ_PREFIX"] = File(runtimeRoot, "security-tools/rizin").absolutePath
                    }
                    environment()["LD_LIBRARY_PATH"] = listOf(
                        File(app.applicationInfo.nativeLibraryDir).path,
                        javaHome.resolve("lib").path, javaHome.resolve("lib/server").path, javaHome.resolve("lib/jli").path,
                        File(runtimeRoot, "lib").path, File(runtimeRoot, "lib64").path, File(runtimeRoot, "network/lib").path, File(runtimeRoot, "security-tools/rizin/lib").path, File(runtimeRoot, "security-tools/rizin/lib64").path,
                        File(app.filesDir, "radare2/lib").path, File(app.filesDir, "libs").path,
                        installedTools.libraryDirectories().map { it.absolutePath }.joinToString(File.pathSeparator),
                        if (command == "r2" || command == "radare2") radare2LibraryDirectories().map { it.absolutePath }.joinToString(File.pathSeparator) else "",
                        System.getenv("LD_LIBRARY_PATH").orEmpty()
                    ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
                    environment()["COMPOSER_HOME"] = File(home, ".composer").apply { mkdirs() }.absolutePath
                    environment()["npm_config_cache"] = File(home, ".npm").apply { mkdirs() }.absolutePath
                    environment()["npm_package_config_node_gyp_nodedir"] = File(runtimeRoot, "node").absolutePath
                    if (command == "r2" || command == "radare2") {
                        environment()["R2_PREFIX"] = File(app.filesDir, "radare2").absolutePath
                        environment()["R2_LIBR_PLUGINS"] = File(app.filesDir, "r2work/radare2/plugins").absolutePath
                        environment()["R2_LIBDIR"] = File(app.filesDir, "radare2/lib").absolutePath
                        environment()["R2_DATDIR"] = File(app.filesDir, "r2work/radare2").absolutePath
                    }
                    environment()["PYTHONNOUSERSITE"] = "1"
                    environment()["TERM"] = "dumb"
                    request.arguments["input_file"]?.takeIf { it.isNotBlank() }?.let { environment()["ORESHNIK_PREVIOUS_OUTPUT_FILE"] = it }
                    resourceManager.configureChildProcess(environment(), command, commandArgs)
                }.start()
            request.onProgress?.invoke(ToolProgressUpdate(progressTitle, "Process started · monitoring operation…"))
            val runningProcess = process ?: error("Process failed to start.")
            active.set(runningProcess)
            val outputLimitExceeded = AtomicBoolean(false)
            val outputCaptureError = AtomicReference<Throwable?>(null)
            val outputThread = Thread({
                try {
                    runningProcess.inputStream.use { input ->
                        FileOutputStream(logFile, false).use { fileOutput ->
                            val buffer = ByteArray(16 * 1024)
                            var written = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                val allowed = (MAX_PROCESS_LOG_BYTES - written).coerceAtLeast(0L)
                                    .coerceAtMost(count.toLong()).toInt()
                                if (allowed > 0) {
                                    fileOutput.write(buffer, 0, allowed)
                                    written += allowed
                                }
                                if (allowed < count) outputLimitExceeded.set(true)
                                // Continue draining after the cap so the child cannot block on a full pipe.
                            }
                            fileOutput.flush()
                        }
                    }
                } catch (error: Throwable) {
                    outputCaptureError.set(error)
                }
            }, "oreshnik-workspace-output").apply {
                isDaemon = true
                start()
            }
            var reported = 0L
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout)
            val logReader = RandomAccessFile(logFile, "r")
            try {
                while (runningProcess.isAlive && System.nanoTime() < deadline && !outputLimitExceeded.get()) {
                    delay(350)
                    val size = logReader.length()
                    if (size > reported) {
                        // File offsets are bytes, not UTF-8 character indices. Read only the new
                        // tail window; never reload the entire growing log on every progress tick.
                        val readFrom = maxOf(reported, size - MAX_PROGRESS_READ_BYTES)
                        logReader.seek(readFrom)
                        val bytes = ByteArray((size - readFrom).toInt())
                        logReader.readFully(bytes)
                        val chunk = String(bytes, StandardCharsets.UTF_8)
                        if (chunk.isNotBlank()) {
                            onProgress?.invoke(chunk.takeLast(3500))
                            val percent = if (command == "7zz") {
                                Regex("""(?m)^ *([0-9]{1,3})%""").findAll(chunk).lastOrNull()
                                    ?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it in 0L..100L }
                            } else null
                            request.onProgress?.invoke(
                                ToolProgressUpdate(
                                    title = progressTitle,
                                    detail = processProgressDetail(command, args, chunk),
                                    completedUnits = percent,
                                    totalUnits = percent?.let { 100L }
                                )
                            )
                        }
                        reported = size
                    }
                }
            } finally {
                logReader.close()
            }
            val timedOut = runningProcess.isAlive && !outputLimitExceeded.get()
            if (timedOut || outputLimitExceeded.get()) {
                WorkspaceProcessTreeTerminator.terminate(runningProcess)
            }
            outputThread.join(2000)
            outputCaptureError.get()?.let { captureError ->
                AppFileLogger.warn("WorkspaceCommand", "Unable to capture all process output: " + (captureError.message ?: captureError.javaClass.simpleName))
            }
            if (outputThread.isAlive) {
                runCatching { runningProcess.inputStream.close() }
                outputThread.join(1000)
            }
            val output = readLogTail(logFile, MAX_OUTPUT)
            workspaceAccess.syncToSelected()
            if (outputLimitExceeded.get()) {
                ToolResult(false, command + " exceeded the " + (MAX_PROCESS_LOG_BYTES / (1024 * 1024)) +
                    " MiB output limit and was stopped.\n\n" + output, "command_output_limit")
            } else if (timedOut) {
                AppFileLogger.error("WorkspaceCommand", "$command timed out after $timeout seconds")
                if (command in NDK_TOOLCHAIN_COMMANDS) {
                    AppFileLogger.functionEvent("NdkToolchain", "execute", "TIMED_OUT",
                        "command=$command timeoutSeconds=$timeout elapsedMs=${android.os.SystemClock.elapsedRealtime() - ndkToolchainStartedAt}")
                }
                ToolResult(false, command + " timed out after " + timeout + "s and was stopped.\n\n" + output, "command_timeout")
            } else {
                val code = runningProcess.exitValue()
                request.onProgress?.invoke(
                    ToolProgressUpdate(
                        title = progressTitle,
                        detail = if (code == 0) "Process finished successfully." else "Process ended with exit code " + code + ".",
                        completedUnits = if (code == 0) 100L else null,
                        totalUnits = if (code == 0) 100L else null
                    )
                )
                if (command in NDK_TOOLCHAIN_COMMANDS) {
                    AppFileLogger.functionEvent("NdkToolchain", "execute", if (code == 0) "SUCCESS" else "FAILED",
                        "command=$command exitCode=$code elapsedMs=${android.os.SystemClock.elapsedRealtime() - ndkToolchainStartedAt} outputChars=${output.length}")
                }
                WorkspaceCommandArgumentPolicy.pmapFailureMessage(code, output)
                    ?.takeIf { command == "pmap" && code != 0 }
                    ?.let { diagnostic ->
                        return@withContext ToolResult(false, "Command: pmap " + args.joinToString(" ") +
                            "\nExit code: $code\n\n$diagnostic", "pmap_no_diagnostic")
                    }
                val noSearchMatches = command == "rg" && code == 1
                val commandSucceeded = LegacyWorkspaceCommandAdapter.isSuccessfulExit(command, code)
                if (noSearchMatches) {
                    request.onProgress?.invoke(
                        ToolProgressUpdate(progressTitle, "Search completed · no matches found.")
                    )
                } else if (code != 0) {
                    AppFileLogger.warn("WorkspaceCommand",
                        "$command exited with code $code; outputChars=${output.length}; " +
                            AppFileLogger.redactForDiagnostics(output.take(500), 500))
                }
                ToolResult(commandSucceeded, "Command: " + command + " " + args.joinToString(" ") +
                    "\nProject: " + relative.ifBlank { "." } + "\nExit code: " + code +
                    if (noSearchMatches) " (no matches; search completed normally)\n\n" + output
                    else "\n\n" + output,
                    if (commandSucceeded) null else "command_failed")
            }
        } catch (cancelled: CancellationException) {
            cancel()
            if (commandForDiagnostics in NDK_TOOLCHAIN_COMMANDS) {
                AppFileLogger.functionEvent("NdkToolchain", "execute", "CANCELLED",
                    "command=$commandForDiagnostics elapsedMs=${if (ndkToolchainStartedAt > 0) android.os.SystemClock.elapsedRealtime() - ndkToolchainStartedAt else 0L}")
            }
            throw cancelled
        } catch (error: IllegalArgumentException) {
            AppFileLogger.warn("WorkspaceCommand", "Rejected command arguments or policy check: " + (error.message ?: "invalid arguments"))
            ToolResult(false, error.message ?: "Invalid command arguments.", "invalid_arguments")
        } catch (error: Exception) {
            if (commandForDiagnostics in NDK_TOOLCHAIN_COMMANDS) {
                AppFileLogger.functionEvent("NdkToolchain", "execute", "FAILED",
                    "command=$commandForDiagnostics errorType=${error.javaClass.simpleName}")
            }
            AppFileLogger.error("WorkspaceCommand", "Command execution failed", error)
            ToolResult(false, error.message ?: "Command execution failed", "command_runner_error")
        } finally {
            process?.let(WorkspaceProcessTreeTerminator::terminate)
            if (workspaceAccess.hasPendingLocalChanges) {
                runCatching { workspaceAccess.syncToSelected() }
                    .onFailure { AppFileLogger.error("WorkspaceCommand", "Deferred linked-folder push failed; local changes remain preserved in the mirror.", it) }
            }
            active.compareAndSet(process, null)
            log?.delete()
        }
    }

    private fun executeLocalPreviewAction(request: ToolRequest, action: String): ToolResult {
        return when (action) {
            "preview_start" -> {
                val workspaceRoot = workspace.canonicalFile
                val relativeProject = request.arguments["project"].orEmpty().trim()
                val project = if (relativeProject.isBlank() || relativeProject == ".") {
                    workspaceRoot
                } else {
                    File(workspaceRoot, relativeProject).canonicalFile
                }
                require(project.isDirectory &&
                    (project.path == workspaceRoot.path || project.path.startsWith(workspaceRoot.path + File.separator))) {
                    "The selected website project must be a directory inside the current Oreshnik workspace."
                }

                val requestedDirectory = request.arguments["directory"].orEmpty().trim()
                val candidates = if (requestedDirectory.isNotBlank()) {
                    listOf(requestedDirectory)
                } else {
                    listOf("dist", "build", "out", "public", "www", ".")
                }
                val documentRoot = candidates.asSequence().map { candidate ->
                    File(project, candidate).canonicalFile
                }.firstOrNull { candidate ->
                    candidate.isDirectory &&
                        (candidate.path == project.path || candidate.path.startsWith(project.path + File.separator)) &&
                        File(candidate, "index.html").isFile
                } ?: return ToolResult(
                    false,
                    "No static website entry point (index.html) was found. Build the web project first, or pass directory=dist/build/out/public (relative to the project) containing index.html.",
                    "preview_entry_missing"
                )

                synchronized(PREVIEW_SERVER_LOCK) {
                    localPreviewServers.entries.toList().forEach { entry ->
                        if (!entry.value.isRunning) {
                            localPreviewServers.remove(entry.key, entry.value)
                            entry.value.close()
                        }
                    }
                    val port = request.arguments["port"]?.toIntOrNull() ?: 0
                    val existing = localPreviewServers.entries.firstOrNull { (_, activeServer) ->
                        activeServer.isRunning &&
                            activeServer.documentRootPath == documentRoot.canonicalPath &&
                            (port == 0 || activeServer.port == port)
                    }
                    if (existing != null) {
                        val (id, server) = existing
                        ToolResult(
                            true,
                            "Local website preview is already running for this project.\nURL: ${server.url}\nserver_id: $id\nFolder: ${documentRoot.name}\nReusing the existing loopback server; no second listener was created."
                        )
                    } else {
                        val server = LocalWebPreviewServer(documentRoot, port)
                        val actualPort = server.start()
                        val id = UUID.randomUUID().toString().replace("-", "").take(10)
                        localPreviewServers[id] = server
                        AppFileLogger.info(
                            "WebPreview",
                            "Started loopback website preview · id=$id · port=$actualPort · root=${documentRoot.name}" +
                                if (server.didFallbackToEphemeralPort) " · requested port $port busy; using an available port" else ""
                        )
                        val portNotice = if (server.didFallbackToEphemeralPort) {
                            "\nRequested port $port was already occupied; using available port $actualPort instead."
                        } else ""
                        ToolResult(
                            true,
                            "Local website preview started.\nURL: ${server.url}\nserver_id: $id\nFolder: ${documentRoot.name}$portNotice\nBound to 127.0.0.1 only; this preview is not exposed to the LAN. Open the URL with browser_use, then use inspect and screenshot to review the rendered site. Stop it later with action=preview_stop and this server_id."
                        )
                    }
                }
            }
            "preview_status" -> {
                localPreviewServers.entries.toList().forEach { entry ->
                    if (!entry.value.isRunning) {
                        localPreviewServers.remove(entry.key, entry.value)
                        entry.value.close()
                    }
                }
                if (localPreviewServers.isEmpty()) {
                    ToolResult(true, "No local website preview servers are running.")
                } else {
                    val report = localPreviewServers.entries.sortedBy { it.key }.joinToString("\n") { (id, server) ->
                        "$id · ${server.url} · ${if (server.isRunning) "running" else "stopped"}"
                    }
                    ToolResult(true, "Local website previews:\n$report")
                }
            }
            "preview_stop" -> {
                val id = request.arguments["server_id"].orEmpty().trim()
                if (id.isBlank()) {
                    val count = localPreviewServers.size
                    localPreviewServers.values.toList().forEach { it.close() }
                    localPreviewServers.clear()
                    ToolResult(true, "Stopped $count local website preview server(s).")
                } else {
                    val server = localPreviewServers.remove(id)
                    if (server == null) ToolResult(true, "Preview server $id is already stopped or is no longer active.")
                    else {
                        server.close()
                        AppFileLogger.info("WebPreview", "Stopped loopback website preview · id=$id")
                        ToolResult(true, "Local website preview $id stopped.")
                    }
                }
            }
            else -> ToolResult(false, "Unsupported local preview action.", "preview_action_unsupported")
        }
    }

    private fun runFileInspection(project: File, args: List<String>): ToolResult {
        FileInspectionArguments.informationalOutput(args)?.let { return ToolResult(true, it) }
        val unsupported = FileInspectionArguments.unsupportedOptions(args)
        if (unsupported.isNotEmpty()) {
            return ToolResult(
                false,
                "file: unsupported option(s): " + unsupported.joinToString(", ") + "\n" +
                    FileInspectionArguments.USAGE,
                "unsupported_option"
            )
        }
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

    private suspend fun runEmbeddedGit(project: File, args: List<String>): ToolResult =
        GIT_RUNTIME_MUTEX.withLock {
            val token = AtomicBoolean(false)
            val thread = Thread.currentThread()
            activeCancellations.add(token)
            activeEmbeddedThreads.add(thread)
            try {
                workspaceAccess.markLocalChangesPending()
                val result = EmbeddedGitRunner(project, token, File(home, ".gitconfig")).execute(args)
                if (token.get()) {
                    ToolResult(false, "Git operation was cancelled.", "git_execution_cancelled")
                } else {
                    workspaceAccess.syncToSelected()
                    result
                }
            } finally {
                activeCancellations.remove(token)
                activeEmbeddedThreads.remove(thread)
                Thread.interrupted()
            }
        }

    private suspend fun runEmbeddedPhp(
        command: String,
        project: File,
        args: List<String>,
        timeoutSeconds: Long
    ): ToolResult = PHP_RUNTIME_MUTEX.withLock {
            val token = AtomicBoolean(false)
            val thread = Thread.currentThread()
            activeCancellations.add(token)
            activeEmbeddedThreads.add(thread)
            var temporaryScript: File? = null
            var temporaryIni: File? = null
            try {
                if (Build.VERSION.SDK_INT < 28) {
                    ToolResult(
                        false,
                        "Embedded PHP 8.4 requires Android API 28 or newer on this device.",
                        "php_api_unsupported"
                    )
                } else {
                    val ini = File(runtimeRoot, "php/php.ini")
                    if (!isEmbeddedPhpAvailable()) {
                        ToolResult(
                            false,
                            "The embedded PHP runtime is incomplete for this APK: php.ini, libphp.so and the PHP JNI library must all be installed. Run workspace_preview_control with action=capabilities to repair bundled files; local PHP-stub APKs cannot run Laravel or Composer.",
                            "php_runtime_missing"
                        )
                    } else {
                        try {
                            val phpTimeout = timeoutSeconds.coerceIn(1, 600)
                            // Keep the temporary INI beside php.ini so extension_dir and
                            // other relative paths continue resolving from the runtime folder.
                            val effectiveIni = File.createTempFile("oreshnik-php-run-", ".ini", ini.parentFile).also {
                                val original = ini.readText()
                                val timeoutRegex = Regex("(?m)^\\s*max_execution_time\\s*=.*$")
                                val timeoutConfig = "max_execution_time=$phpTimeout"
                                val updated = if (timeoutRegex.containsMatchIn(original)) {
                                    original.replace(timeoutRegex, timeoutConfig)
                                } else {
                                    original.trimEnd() + "\n" + timeoutConfig + "\n"
                                }
                                it.writeText(updated)
                                temporaryIni = it
                            }
                            val script: File
                            val scriptArgs: List<String>
                            if (command == "composer") {
                                script = embeddedComposerEntrypoint()
                                    ?: throw IllegalStateException(
                                        "Bundled Composer source entrypoint is missing or unreadable. Run workspace_preview_control with action=capabilities to extract or repair the bundled PHP/Composer runtime."
                                    )
                                require(File(runtimeRoot, "composer/vendor/autoload.php").isFile) {
                                    "Bundled Composer vendor/autoload.php is missing. Run workspace_preview_control with action=capabilities to repair the bundled runtime."
                                }
                                if (args.firstOrNull()?.lowercase() in setOf("self-update", "selfupdate")) {
                                    return@withLock ToolResult(
                                        false,
                                        "Composer self-update requires the PHP PHAR extension, which is not included in Oreshnik's embedded PHP runtime. Update Oreshnik to receive the bundled Composer version instead.",
                                        "composer_self_update_unsupported"
                                    )
                                }
                                scriptArgs = args
                            } else {
                                val plan = when (val parsed = EmbeddedPhpCommandParser.parse(args)) {
                                    is EmbeddedPhpCommandParseResult.Ready -> parsed.plan
                                    is EmbeddedPhpCommandParseResult.Rejected -> {
                                        return@withLock ToolResult(false, parsed.message, parsed.errorCode)
                                    }
                                }
                                scriptArgs = plan.scriptArguments
                                when (plan.mode) {
                                    EmbeddedPhpCommandPlan.Mode.VERSION -> {
                                        temporaryScript = File.createTempFile("oreshnik-php-version-", ".php", app.cacheDir)
                                        temporaryScript!!.writeText("<?php echo 'PHP ' . PHP_VERSION . PHP_EOL;")
                                        script = temporaryScript!!
                                    }
                                    EmbeddedPhpCommandPlan.Mode.MODULES -> {
                                        temporaryScript = File.createTempFile("oreshnik-php-modules-", ".php", app.cacheDir)
                                        temporaryScript!!.writeText("<?php echo implode(PHP_EOL, get_loaded_extensions()) . PHP_EOL;")
                                        script = temporaryScript!!
                                    }
                                    EmbeddedPhpCommandPlan.Mode.INFO -> {
                                        temporaryScript = File.createTempFile("oreshnik-php-info-", ".php", app.cacheDir)
                                        temporaryScript!!.writeText("<?php phpinfo();")
                                        script = temporaryScript!!
                                    }
                                    EmbeddedPhpCommandPlan.Mode.INLINE -> {
                                        temporaryScript = File.createTempFile("oreshnik-php-inline-", ".php", app.cacheDir)
                                        temporaryScript!!.writeText("<?php\n" + (plan.inlineCode ?: ""))
                                        script = temporaryScript!!
                                    }
                                    EmbeddedPhpCommandPlan.Mode.FILE -> {
                                        val requestedPath = requireNotNull(plan.scriptPath)
                                        script = File(project, requestedPath).canonicalFile
                                        require(
                                            script.path.startsWith(project.canonicalPath + File.separator) ||
                                                script == project
                                        ) { "PHP script must stay inside the selected project" }
                                        require(script.isFile) { "PHP script not found: " + requestedPath }
                                    }
                                }
                            }

                            val phpHome = File(home, "php-home").apply { mkdirs() }
                            File(phpHome, ".composer").mkdirs()
                            File(phpHome, "tmp").mkdirs()
                            // php_embed runs inside this process. Java interruption cannot safely
                            // preempt Zend execution; Stop is acknowledged when the JNI call returns.
                            val raw = PhpRunner().runPhpFile(
                                script.absolutePath,
                                effectiveIni.absolutePath,
                                project.absolutePath,
                                phpHome.absolutePath,
                                scriptArgs.toTypedArray()
                            )
                            val exitMarker = raw.substringBefore('\n')
                            val exitCode = exitMarker.removePrefix("EXIT:").toIntOrNull() ?: 1
                            val output = raw.substringAfter('\n', "")
                            if (token.get()) {
                                ToolResult(
                                    false,
                                    "PHP stop was requested; the embedded native PHP call has returned.",
                                    "php_execution_cancelled"
                                )
                            } else {
                                ToolResult(
                                    exitCode == 0,
                                    "Command: " + command + " " + args.joinToString(" ") +
                                        "\nRuntime: embedded PHP 8.4\nExit code: " + exitCode +
                                        "\n\n" + output.takeLast(MAX_OUTPUT),
                                    if (exitCode == 0) null else "php_execution_failed"
                                )
                            }
                        } catch (error: Throwable) {
                            if (token.get()) {
                                AppFileLogger.warn("PHP", "PHP stop was requested while the native PHP call was active.")
                                ToolResult(
                                    false,
                                    "PHP stop was requested; the native embedded PHP call has returned.",
                                    "php_execution_cancelled"
                                )
                            } else {
                                AppFileLogger.error("PHP", "Embedded PHP execution failed", error)
                                ToolResult(
                                    false,
                                    "Embedded PHP error: " + (error.message ?: error.javaClass.simpleName),
                                    "php_runtime_error"
                                )
                            }
                        }
                    }
                }
            } finally {
                temporaryScript?.delete()
                temporaryIni?.delete()
                activeCancellations.remove(token)
                activeEmbeddedThreads.remove(thread)
                Thread.interrupted()
            }
        }

    private suspend fun runEmbeddedPython(
        command: String,
        project: File,
        args: List<String>,
        timeout: Long,
        stdin: String = ""
    ): ToolResult =
        PYTHON_RUNTIME_MUTEX.withLock {
        val token = AtomicBoolean(false)
        val thread = Thread.currentThread()
        activeCancellations.add(token)
        activeEmbeddedThreads.add(thread)
        try {
            if (!Python.isStarted()) Python.start(AndroidPlatform(app))
            val payload = Python.getInstance().getModule("oreshnik_python_runner")
                .callAttr(
                    "run_command",
                    command,
                    project.absolutePath,
                    JSONArray(args).toString(),
                    timeout.toInt(),
                    token,
                    JSONArray(listOf(File(runtimeRoot, "security-tools/python/site-packages").absolutePath)).toString(),
                    stdin
                ).toString()
            val result = JSONObject(payload)
            val exitCode = result.optInt("exit_code", 1)
            val output = result.optString("output", "(no output)").takeLast(MAX_OUTPUT)
            ToolResult(exitCode == 0, "Command: " + command + " " + args.joinToString(" ") +
                "\nRuntime: bundled CPython 3.13\nProject: " + project.absolutePath +
                "\nExit code: " + exitCode + "\n\n" + output,
                when (exitCode) {
                    0 -> null
                    124 -> "python_execution_timeout"
                    130 -> "python_execution_cancelled"
                    else -> "python_execution_failed"
                })
        } catch (error: Exception) {
            if (token.get()) {
                AppFileLogger.warn("Python", "Python cancellation was requested while the interpreter call was active.")
                ToolResult(false, "Python execution was cancelled.", "python_execution_cancelled")
            } else {
                AppFileLogger.error("Python", "Embedded Python execution failed", error)
                ToolResult(false, "Embedded Python error: " + (error.message ?: error.javaClass.simpleName), "python_runtime_error")
            }
        } finally {
            activeCancellations.remove(token)
            activeEmbeddedThreads.remove(thread)
            Thread.interrupted()
        }
    }
    private fun runEmbeddedGrep(project: File, args: List<String>): ToolResult {
        WorkspaceCommandArgumentPolicy.grepInformationalOutput(args)?.let { return ToolResult(true, it) }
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
            val root = project.canonicalFile
            val targets = positional.drop(1).ifEmpty { listOf(".") }
            val files = linkedMapOf<String, File>()
            fun collect(candidate: File) {
                if (files.size >= 10000 || Files.isSymbolicLink(candidate.toPath())) return
                val file = candidate.canonicalFile
                if (file.path != root.path && !file.path.startsWith(root.path + File.separator)) return
                when {
                    file.isFile -> files.putIfAbsent(file.path, file)
                    file.isDirectory && recursive -> file.listFiles()?.forEach(::collect)
                }
            }
            targets.forEach { target ->
                val supplied = File(root, target)
                require(!Files.isSymbolicLink(supplied.toPath())) {
                    "grep does not follow symbolic links."
                }
                val file = supplied.canonicalFile
                require(file.path == root.path || file.path.startsWith(root.path + File.separator)) {
                    "grep paths must stay inside the selected project"
                }
                collect(supplied)
            }

            val output = StringBuilder()
            var matchingLines = 0
            var matchingFiles = 0
            files.values.forEach { file ->
                if (file.length() > 2_000_000) return@forEach
                val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
                if (content.indexOf('\u0000') >= 0) return@forEach
                var fileMatched = false
                content.lineSequence().forEachIndexed { index, line ->
                    val found = regex.containsMatchIn(line)
                    if (found.xor(invert)) {
                        matchingLines++
                        fileMatched = true
                        if (!listFiles && output.length < MAX_OUTPUT) {
                            if (files.size > 1) output.append(file.relativeTo(root).path).append(':')
                            if (showLineNumbers) output.append(index + 1).append(':')
                            output.append(line).append('\n')
                        }
                    }
                }
                if (listFiles && fileMatched) {
                    matchingFiles++
                    if (output.length < MAX_OUTPUT) output.append(file.relativeTo(root).path).append('\n')
                }
            }
            val count = if (listFiles) matchingFiles else matchingLines
            val unit = if (listFiles) "matching file(s)" else "matching line(s)"
            // Zero matching lines is a valid completed search, not an execution failure.
            // Returning success prevents models from repeating the same no-match query.
            ToolResult(true, "grep: $count $unit" +
                if (count == 0) " (no matches; search completed normally)\n"
                else "\n" + output.toString().take(MAX_OUTPUT))
        } catch (error: Exception) {
            AppFileLogger.warn("WorkspaceGrep", "Workspace search rejected or failed: " + (error.message ?: error.javaClass.simpleName))
            ToolResult(false, "grep: ${error.message}", "grep_error")
        }
    }

    private fun isHeadlessToolAvailable(command: String): Boolean {
        if (command in PYTHON_SECURITY_TOOLS) {
            val dir = File(runtimeRoot, "security-tools/python")
            if (command == "r2" || command == "radare2") {
            val launcher = File(app.applicationInfo.nativeLibraryDir, "libexec_r2.so")
            return launcher.isFile && launcher.canExecute() &&
                radare2MainLibraryDirectories().isNotEmpty()
        }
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
        return resolve(command)?.let { it.isFile && it.canExecute() } == true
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
