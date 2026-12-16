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
        description = "Workspace preview/capability control tool. It is advertised to the model as workspace_preview_control. Use workspace_command_run for one direct command (both command and args are required) and workspace_command_pipeline for coordinated steps (command and args are required in every step). Use workspace_preview_control action=capabilities to discover installed commands and enabled Settings categories. For JADX, use command=jadx and provide the input APK/Dex/JAR/AAB file in args, for example args=[\"-d\",\"decompiled\",\"app.apk\"]; if exactly one supported input file exists in the project and args omit it, Oreshnik selects that file, otherwise specify the intended input explicitly. Use workspace_command_pipeline for up to 12 coordinated steps; preview_start/preview_status/preview_stop control a loopback-only static-file preview. Disabled categories block direct top-level commands; they do not sandbox child commands invoked by shells or interpreters. Scanner target checks are best-effort validation of recognized direct-command flags, not a network boundary. Only test systems you own or are explicitly authorized to assess. Pipeline roles are run, diagnose, repair and verify. Failed steps can continue only with continue_on_error=true, and an earlier failure is counted as recovered only after a successful final verify step explicitly sets recovers_previous_failures=true. Verify file edits, builds and repairs with an independent tool rather than trusting a completion message. Read-only proc-maps, proc-smaps and proc-status inspect only OS-permitted process metadata; they do not edit memory or inject code. Python, pip, virtual environments, Bash/sh and Java run inside the bundled Ubuntu ARM64 PRoot environment. Linux APK analysis, reverse-engineering and web-scanning tools are installed inside that Ubuntu environment rather than as separate Android runtime bundles. They can be invoked directly, from scripts or as child processes. AI package administration can use Ubuntu apt update, apt upgrade, apt install/remove, dpkg and pip; Bash/sh scripts, Python subprocesses and Java tools execute inside the same Ubuntu environment. Android-native Node.js/npm and PHP/Composer remain available as Oreshnik integrations; Eclipse JGit remains an in-process Git adapter. Installed Ubuntu commands are rediscovered after successful package operations. Inspect planned changes and obtain approval before purge, full-upgrade, repository/key changes or removal of critical packages. Embedded Git via Eclipse JGit 7.8.1 (local repositories and HTTPS remotes). Invoke Git through workspace_command_run with command=git and subcommands in args; Git is embedded and is not a standalone shell executable. Other runtimes include Android Node.js/npm and embedded PHP/Composer. For Laravel, call workspace_command_run directly with command=composer and args=[\"install\",\"--no-scripts\"] (or [\"update\",\"--no-scripts\"]); then run Artisan directly with command=php and args=[\"artisan\",\"package:discover\"] or the required Artisan task. Composer lifecycle scripts that spawn a standalone php child process are not supported by the embedded adapter, so suppress those hooks during Composer and invoke Artisan separately. For new projects use composer args=[\"create-project\",\"laravel/laravel\",\"project-name\",\"--no-scripts\"], then run the needed Artisan commands. PHP supports script.php, -f, -r, -v, -m, -i and no-op -e/-q flags; the bundled php.ini is fixed, so -c/-d/-n overrides are rejected explicitly. PHP and Composer are in-process adapters, not standalone shell/PATH executables: do not invoke them through bash/sh, nohup or Gradle. Run workspace_preview_control with action=capabilities to extract or repair the bundled runtime. PHP -S is not exposed; preview_start serves static files only, Android/Bionic OpenJDK 21, Kotlin CLI 2.4.21, a detected Gradle CLI when installed, Apktool, FFmpeg/FFprobe for local video and audio processing, SSH/SFTP/SCP, curl FTP/FTPS, SMB2/3, Radare2, Rizin, Smali/Baksmali and headless security tools when installed. After Settings > Android build environment installs and verifies SDK platforms 35/36 and Build Tools 36.0.0, Android/Bionic aapt/aapt2/aidl/zipalign and Java D8/R8/apksigner commands become available. On ARM64 devices, the bundled Android/Bionic Clang 21.1.8 toolchain exposes clang/clang++, LLD and LLVM binutils with the official Android NDK r30 sysroot for direct C/C++ builds. Gradle externalNativeBuild/ndk-build still uses the desktop CI builder because the NDK's Linux-host CMake/Gradle integration executables are not Android/Bionic programs. Security assessment is enabled by default. Direct scanner target checks are best-effort and do not constrain shell/interpreter code or child processes. Project code execution requires explicit permission. The embedded PHP engine runs in-process, so Stop is acknowledged after its native PHP call returns rather than forcibly terminating a running PHP script.",
        permissionLabel = "Execute approved development, build, search and network commands in the selected project folder",
        requiresNetwork = true
    )

    fun cancel() {
        activeCancellations.forEach { it.set(true) }
        activeEmbeddedThreads.forEach { it.interrupt() }
        active.get()?.let(WorkspaceProcessTreeTerminator::requestTermination)
    }

    /** Commands the agent may safely advertise: built-ins/embedded runtimes plus executables verified on this device. */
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
        val ubuntuAdapters = if (ubuntu.isCommandAvailable("rizin") &&
            isCommandCategoryEnabled("binsider")) listOf("binsider") else emptyList()
        val androidCommands = ANDROID_NATIVE_COMMANDS.filter { command ->
            isCommandCategoryEnabled(command) &&
                resolve(command)?.let { it.isFile && it.canExecute() } == true
        } + PROCESS_INSPECTION_COMMANDS
        return (androidCommands + ubuntuCommands +
            installedTools.listCommandNames().filter(::isCommandCategoryEnabled))
            .distinct().sorted()
    }

    fun capabilityReport(): String = buildString {
        appendLine("Oreshnik workspace command capability report")
        appendLine("Available commands: " + availableCommands().joinToString(", ").ifBlank { "none" })
        appendLine()
        appendLine(UbuntuRuntimeManager(app).runtimeDescription())
        appendLine()
        appendLine("Embedded Python: removed. Python, pip, virtual environments and subprocesses execute inside Ubuntu.")
        appendLine("APK analysis, reverse-engineering and web-scanning tools use the Ubuntu command environment.")
        appendLine("APT/dpkg and supported language package managers are available through workspace_command_run.")
        appendLine("Install/upgrade operations modify the persistent Ubuntu userspace. Inspect planned package changes first; request explicit user approval before purge, full-upgrade, repository/key changes or removal of critical packages. Package-manager mutations are serialized; process cancellation and output limits remain managed by Oreshnik.")
        append("Authorized security target scope: " +
            authorizedSecurityTargets().joinToString(", ").ifBlank { "not configured; active security tests are blocked" })
    }

    fun runtimeStatus(): String = buildString {
        appendLine(UbuntuRuntimeManager(app).runtimeDescription())
        appendLine("Android-only integrations: " +
            ANDROID_NATIVE_COMMANDS.filter { resolve(it)?.canExecute() == true }
                .joinToString(", ").ifBlank { "none detected" })
        appendLine("User-installed tools: " +
            installedTools.listCommandNames().joinToString(", ").ifBlank { "none" })
    }

    fun runtimeDetails(): String = buildString {
        val ubuntu = UbuntuRuntimeManager(app)
        appendLine(ubuntu.runtimeDescription())
        appendLine("Ubuntu root: " + ubuntu.rootfs.absolutePath)
        appendLine("Android ABI: " + (Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"))
        appendLine("Android-native command adapters: " +
            ANDROID_NATIVE_COMMANDS.filter { resolve(it)?.canExecute() == true }.joinToString(", ").ifBlank { "none detected" })
        appendLine("Custom installed tools: " +
            installedTools.listCommandNames().joinToString(", ").ifBlank { "none" })
        appendLine("Security target scope: " +
            authorizedSecurityTargets().joinToString(", ").ifBlank { "not configured" })
    }

    override suspend fun execute(request: ToolRequest): ToolResult = withContext(Dispatchers.IO) {
        var process: Process? = null
        var log: File? = null
        var ubuntuRuntimeForCleanup: UbuntuRuntimeManager? = null
        var ubuntuPackageLockAcquired = false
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
                val ubuntu = UbuntuRuntimeManager(app)
                if (ubuntu.isBundledPayloadPresent() && !ubuntu.isInstalled()) {
                    ubuntu.installBundled { name, done, total, eta ->
                        request.onProgress?.invoke(
                            ToolProgressUpdate(
                                "Preparing Ubuntu Linux runtime", name.substringAfterLast('/'),
                                done.toLong(), total.toLong(), eta, newOperation = done <= 1
                            )
                        )
                    }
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
            val ubuntuRuntime = UbuntuRuntimeManager(app)
            ubuntuRuntimeForCleanup = ubuntuRuntime
            if (ubuntuRuntime.isBundledPayloadPresent() && !ubuntuRuntime.isInstalled()) {
                ubuntuRuntime.installBundled { name, done, total, eta ->
                    request.onProgress?.invoke(
                        ToolProgressUpdate(
                            "Preparing Ubuntu Linux runtime", name.substringAfterLast('/'),
                            done.toLong(), total.toLong(), eta, newOperation = done <= 1
                        )
                    )
                }
                invalidateRuntimeCommandCache()
            }
            val installedExecutable = installedTools.resolve(command)
            val ubuntuCommandAvailable = ubuntuRuntime.isCommandAvailable(command) ||
                (command == "binsider" && ubuntuRuntime.isCommandAvailable("rizin"))
            if (command !in COMMANDS && installedExecutable == null && !ubuntuCommandAvailable) {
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
            val stdinBytes = try {
                WorkspaceCommandInput.encode(request.arguments["stdin"])
            } catch (error: IllegalArgumentException) {
                return@withContext ToolResult(
                    false,
                    error.message ?: "Standard input exceeds the 1 MiB limit.",
                    "stdin_too_large"
                )
            }
            if (command in PROCESS_INSPECTION_COMMANDS) {
                return@withContext runProcessInspection(command, args)
            }
            if (command == "frida-server") {
                val manager = rootAccessManager
                    ?: return@withContext ToolResult(false, "Root access manager is unavailable.", "root_unavailable")
                val serverFile = File(app.applicationInfo.nativeLibraryDir, "libexec_sec_frida-server.so")
                require(serverFile.isFile && serverFile.canExecute()) { "Android ARM64 Frida server is not installed in the APK native-library directory." }
                val server = serverFile.canonicalPath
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
            if (command in PYTHON_SECURITY_TOOLS &&
                !WorkspaceSecurityTargetPolicy.isInformationalInvocation(command, args)) {
                validateAuthorizedSecurityTarget(command, args)
            }
            if (command in SECURITY_NETWORK_TOOLS &&
                !WorkspaceSecurityTargetPolicy.isInformationalInvocation(command, args)) {
                validateAuthorizedSecurityTarget(command, args)
            }
            WorkspaceCommandArgumentPolicy.missingSmaliSubcommand(command, args)?.let { message ->
                return@withContext ToolResult(false, message, "subcommand_required")
            }
            // Ubuntu is the single Linux execution environment. Only Android host
            // integrations and read-only process inspection bypass PRoot.
            val useUbuntu = ubuntuCommandAvailable &&
                command !in ANDROID_NATIVE_COMMANDS &&
                command !in PROCESS_INSPECTION_COMMANDS
            if (useUbuntu && ubuntuRuntime.isPackageManagerMutation(command, args)) {
                UBUNTU_PACKAGE_MANAGER_MUTEX.lock()
                ubuntuPackageLockAcquired = true
            }
            val executable = if (useUbuntu) ubuntuRuntime.prootExecutable() else resolve(command)
            if (executable == null) {
                AppFileLogger.warn("WorkspaceCommand", "Requested runtime command is unavailable: command=$command action=$action appAbi=${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
                return@withContext ToolResult(
                    false,
                    command + " is not installed or unavailable on this device. Call workspace_preview_control with action=capabilities to inspect installed runtimes and setup options.",
                    "runtime_missing"
                )
            }
            val commandArgs = if (useUbuntu) {
                if (command == "binsider") {
                    ubuntuRuntime.commandArguments("rizin", listOf("-q", "-c", "iI; iS; iE; izz") + args, project)
                } else {
                    ubuntuRuntime.commandArguments(command, args, project)
                }
            } else args
            // Arbitrary external commands may write anywhere inside the selected project.
            // Mark first so launch failures, cancellation and timeouts cannot allow a later pull
            // to replace an unpushed mirror with stale SAF contents.
            workspaceAccess.markLocalChangesPending()
            log = File(app.cacheDir, "workspace-command-" + UUID.randomUUID() + ".log")
            val path = if (useUbuntu) "/system/bin:/system/xbin" else
                installedTools.executableDirectories().joinToString(File.pathSeparator) + File.pathSeparator +
                    "/system/bin:/system/xbin"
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
            // Keep stdin as a pipe so Python, shells and other Ubuntu tools can
            // receive request-provided input. WorkspaceCommandInput closes the pipe
            // immediately (including for empty input), giving commands a reliable EOF.
            process = ProcessBuilder(listOf(executable.absolutePath) + commandArgs)
                .directory(project)
                .redirectErrorStream(true)
                .apply {
                    if (!useUbuntu) {
                        environment()["HOME"] = home.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["PATH"] = path
                        environment()["TERM"] = "dumb"
                    }
                    environment()["PYTHONNOUSERSITE"] = "1"
                    request.arguments["input_file"]?.takeIf { it.isNotBlank() }?.let {
                        environment()["ORESHNIK_PREVIOUS_OUTPUT_FILE"] = it
                    }
                    resourceManager.configureChildProcess(environment(), command, commandArgs)
                    if (useUbuntu) ubuntuRuntime.configureProot(this)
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
            WorkspaceCommandInput.writeAndClose(runningProcess, stdinBytes)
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
            if (ubuntuPackageLockAcquired) {
                // A failed or interrupted APT/dpkg/pip transaction can still have changed files.
                // Drop the command index before releasing the transaction lock so the next
                // capability lookup sees the actual, recoverable package state.
                runCatching { ubuntuRuntimeForCleanup?.invalidateCommandInventory() }
                    .onFailure { AppFileLogger.warn("UbuntuRuntime", "Could not invalidate the command inventory after a package transaction: ${it.message}") }
                UBUNTU_PACKAGE_MANAGER_MUTEX.unlock()
            }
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

    private fun isHeadlessToolAvailable(command: String): Boolean =
        UbuntuRuntimeManager(app).isCommandAvailable(command)

    private fun authorizedSecurityTargets(): List<String> = WorkspaceSecurityTargetPolicy.authorizedScopes(
        app.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
            .getString("security_scope_hosts", "").orEmpty()
    )

    private fun validateAuthorizedSecurityTarget(command: String, args: List<String>) {
        val host = WorkspaceSecurityTargetPolicy.validate(command, args, authorizedSecurityTargets())
        AppFileLogger.info("SecurityScope", "Scoped direct scanner invocation: $command target=$host")
    }

    /** Runs host-only analysis tools through the app's bundled SSH client without a Termux dependency. */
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
    private fun resolve(command: String): File? {
        installedTools.resolve(command)?.let { return it }
        return when (command) {
            "frida-server" -> File(app.applicationInfo.nativeLibraryDir, "libexec_sec_frida-server.so")
                .takeIf { it.isFile && it.canExecute() }
            "logcat" -> File("/system/bin/logcat").takeIf { it.isFile && it.canExecute() }
            else -> null
        }
    }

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
        "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax", "binsider",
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
        private val UBUNTU_PACKAGE_MANAGER_MUTEX = Mutex()
        /** Shared across tool instances so preview status/stop and duplicate starts see one registry. */
        private val localPreviewServers = ConcurrentHashMap<String, LocalWebPreviewServer>()
        private val PREVIEW_SERVER_LOCK = Any()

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
        private val COMMANDS = listOf(
            "kotlinc", "kotlin", "proc-maps", "proc-smaps", "proc-status", "logcat", "frida-server",
            "java", "javac", "jadx", "apktool", "smali", "baksmali", "dexdump", "binsider",
            "rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax",
            "nuclei", "httpx", "subfinder", "gobuster", "ffuf", "nikto", "sqlmap", "dirsearch",
            "wafw00f", "commix", "xsstrike", "aapt", "aapt2", "aidl", "zipalign", "apksigner",
            "d8", "r8", "clang", "clang++", "ld.lld", "llvm-ar", "llvm-ranlib", "llvm-strip",
            "llvm-objcopy", "llvm-objdump", "llvm-readelf", "llvm-nm", "llvm-size", "llvm-strings",
            "llvm-symbolizer", "llvm-as", "llvm-dis", "llvm-link", "python", "python3", "pip",
            "pip3", "php", "composer", "node", "npm", "npx", "go", "rustc", "cargo", "rustup",
            "sh", "bash", "apt", "apt-get", "apt-cache", "dpkg", "dpkg-query", "gradle",
            "rizin", "grep", "file", "git", "ssh", "sftp", "ftp", "curl",
            "smb2-ls", "smb2-cp", "smbclient", "lftp", "scp", "adb", "fastboot", "sdkmanager",
            "7zz", "rsync", "dig", "openssl", "rg", "nano", "vim", "htop", "strace", "stunnel",
            "xz", "zstd", "gawk", "find", "fd", "xxd", "ncat", "socat", "bvi", "bmore", "bat",
            "bc", "btop", "cpio", "darkhttpd", "dog", "dua", "dust", "eza", "funzip", "fuser",
            "ltrace", "ngrep", "nmon", "pagemon", "pgrep", "pmap", "procs", "pstree", "ps", "top",
            "tmux", "xcp", "gdb", "gdbserver", "bpftool", "wget", "tar", "zip", "unzip",
            "sqlite3", "jq", "make", "cmake", "ninja", "busybox", "ffmpeg", "ffprobe"
        )
        private val ANDROID_NATIVE_COMMANDS = setOf("frida-server", "logcat")
        private val PROCESS_INSPECTION_COMMANDS = setOf("proc-maps", "proc-smaps", "proc-status")
        private val PYTHON_SECURITY_TOOLS = setOf("sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike")
        private val SECURITY_NETWORK_TOOLS = setOf("nuclei", "httpx", "subfinder", "gobuster", "ffuf")
        private const val MAX_OUTPUT = 64000
    }
}
