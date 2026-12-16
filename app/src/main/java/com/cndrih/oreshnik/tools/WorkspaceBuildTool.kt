package com.cndrih.oreshnik.tools

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.OreshnikApplication
import com.cndrih.oreshnik.data.AdaptiveResourceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Gradle builds run in the same Ubuntu PRoot environment exposed to the OpenAI-compatible
 * workspace command tools. The SDK, NDK, JDK and Gradle are Linux/ARM64 packages inside
 * Ubuntu; none of these are duplicated as Android/Bionic command bundles.
 */
class WorkspaceBuildTool(
    context: Context,
    private val workspaceAccess: WorkspaceFolderAccess = WorkspaceFolderAccess(context)
) : AgentTool {
    private val appContext = context.applicationContext
    private val resourceManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        (appContext as? OreshnikApplication)?.adaptiveResourceManager ?: AdaptiveResourceManager(appContext)
    }
    private val root = workspaceAccess.root
    private val activeProcess = AtomicReference<Process?>(null)
    @Volatile var onProgress: ((String) -> Unit)? = null

    override val descriptor = ToolDescriptor(
        id = "workspace_build",
        name = "Workspace build and test runner",
        description = "Run an allow-listed Gradle task inside the selected project, using Oreshnik's persistent Ubuntu ARM64 Linux runtime. Arguments: task (required; tasks, clean, test, testDebugUnitTest, testReleaseUnitTest, check, lint, lintDebug, lintRelease, build, assembleDebug, assembleRelease, bundleDebug, bundleRelease, dependencies, signingReport, sourceSets), project (optional relative workspace folder), timeout_seconds (1–900; defaults to 600). Ubuntu supplies OpenJDK 21, Gradle, Kotlin, Android Platform 36, Build Tools 36.0.0, Platform Tools, CMake and Android NDK/Clang. For Android Gradle projects, install or update Android SDK + Platform Tools in Settings > Ubuntu Linux runtime first. Native C/C++ externalNativeBuild and ndk-build are supported when the Ubuntu SDK/NDK has been installed. Project Gradle scripts execute code; run only trusted projects.",
        permissionLabel = "Execute Gradle build scripts and tests inside the selected project folder"
    )

    fun cancel() {
        activeProcess.get()?.let(WorkspaceProcessTreeTerminator::requestTermination)
    }

    override suspend fun execute(request: ToolRequest): ToolResult = withContext(Dispatchers.IO) {
        var log: File? = null
        var process: Process? = null
        try {
            workspaceAccess.syncFromSelected()
            require(request.arguments["action"].orEmpty().ifBlank { "run" } == "run") {
                "Supported action: run"
            }
            val task = request.arguments["task"].orEmpty().ifBlank { "tasks" }
            require(task in ALLOWED_TASKS) {
                "Task is not allowed. Choose: ${ALLOWED_TASKS.joinToString()}"
            }
            val projectPath = request.arguments["project"].orEmpty().trim()
            val base = root.canonicalFile
            val project = if (projectPath.isBlank()) base else File(base, projectPath).canonicalFile
            require(project.path == base.path || project.path.startsWith(base.path + File.separator)) {
                "Project path escapes the workspace."
            }
            require(project.isDirectory) { "Project directory does not exist." }

            val wrapper = File(project, "gradlew")
            val hasGradleDefinition = listOf(
                "settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts"
            ).any { File(project, it).isFile }
            val isLaravelProject = File(project, "artisan").isFile && File(project, "composer.json").isFile
            WorkspaceBuildValidation.missingPrerequisiteMessage(
                projectPath.ifBlank { "The selected workspace folder" },
                hasGradleDefinition,
                wrapper.isFile,
                isLaravelProject
            )?.let { message ->
                return@withContext ToolResult(false, message, "not_a_gradle_project_or_wrapper_missing")
            }

            val ubuntu = UbuntuRuntimeManager(appContext)
            if (!ubuntu.isInstalled()) {
                if (ubuntu.isBundledPayloadPresent()) {
                    ubuntu.installBundled { name, done, total, eta ->
                        request.onProgress?.invoke(
                            ToolProgressUpdate(
                                "Preparing Ubuntu Linux runtime", name.substringAfterLast('/'),
                                done.toLong(), total.toLong(), eta, newOperation = done <= 1
                            )
                        )
                    }
                }
            }
            if (!ubuntu.isInstalled()) {
                return@withContext ToolResult(
                    false,
                    "Ubuntu Linux runtime is not ready. Install the complete Oreshnik XAPK with its OBB, then open Settings > Ubuntu Linux runtime.",
                    "ubuntu_runtime_missing"
                )
            }

            val usesAndroid = usesAndroidGradlePlugin(project)
            val sdkStatus = AndroidSdkManager(appContext).status()
            if (usesAndroid && !sdkStatus.installed) {
                return@withContext ToolResult(
                    false,
                    "The Android SDK/NDK is not installed or failed verification inside Ubuntu. Open Settings > Ubuntu Linux runtime > Android SDK + Platform Tools and install/update the SDK before building this Android project. ${sdkStatus.message}",
                    "android_sdk_missing"
                )
            }
            if (usesAndroid) AndroidSdkManager(appContext).configureGradleAapt2()

            val command = if (wrapper.isFile) {
                "bash" to listOf("./gradlew", "--no-daemon", "--console=plain", task)
            } else {
                "gradle" to listOf("--no-daemon", "--console=plain", task)
            }
            val processArgs = ubuntu.commandArguments(command.first, command.second, project)
            log = File(appContext.cacheDir, "workspace-gradle-${UUID.randomUUID()}.log")
            log.parentFile?.mkdirs()
            log.createNewFile()
            val builder = ProcessBuilder(listOf(ubuntu.prootExecutable().absolutePath) + processArgs)
                .directory(project)
                .redirectErrorStream(true)
                .redirectOutput(log)
            resourceManager.configureChildProcess(builder.environment(), "gradle", processArgs, forceHeavyTask = true)
            ubuntu.configureProot(builder)

            request.onProgress?.invoke(
                ToolProgressUpdate(progressTitle(task), "Starting Gradle in Ubuntu · ${task}", newOperation = true)
            )
            workspaceAccess.markLocalChangesPending()
            process = builder.start()
            activeProcess.set(process)
            val timeoutSeconds = request.arguments["timeout_seconds"]?.toLongOrNull()?.coerceIn(1, 900) ?: TIMEOUT_SECONDS
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            var reportedLength = 0L
            var outputLimitExceeded = false
            while (process.isAlive && System.nanoTime() < deadline) {
                delay(POLL_INTERVAL_MS)
                if (WorkspaceBuildOutputPolicy.exceedsOutputLimit(log.length())) {
                    outputLimitExceeded = true
                    terminateProcessTree(process)
                    break
                }
                val (delta, nextOffset) = readLogDelta(log, reportedLength)
                if (delta.isNotBlank()) {
                    onProgress?.invoke(delta.takeLast(PROGRESS_CHARS))
                    val taskLine = Regex("""(?m)^> Task (:[^\s]+).*?$""")
                        .findAll(delta).lastOrNull()?.groupValues?.getOrNull(1)
                    val percent = Regex("""(?i)(\d{1,3})%\s+(?:EXECUTING|CONFIGURING|COMPILING|RUNNING)""")
                        .findAll(delta).lastOrNull()?.groupValues?.getOrNull(1)?.toLongOrNull()
                        ?.takeIf { it in 0L..100L }
                    request.onProgress?.invoke(
                        ToolProgressUpdate(
                            title = progressTitle(task),
                            detail = taskLine?.let { "Gradle task ${it}" } ?: "Gradle is processing project tasks…",
                            completedUnits = percent,
                            totalUnits = percent?.let { 100L }
                        )
                    )
                }
                reportedLength = nextOffset
            }
            val timedOut = process.isAlive
            if (timedOut) terminateProcessTree(process)
            val output = readLogTail(log, MAX_OUTPUT_CHARS)
            workspaceAccess.syncToSelected()
            val sdkSummary = if (usesAndroid) {
                "Android SDK/NDK: ${sdkStatus.message}"
            } else {
                "Android SDK/NDK: not required for this project"
            }
            if (outputLimitExceeded) {
                request.onProgress?.invoke(ToolProgressUpdate(progressTitle(task), "Build stopped after exceeding the 12 MiB output safety limit."))
                ToolResult(false, "Gradle produced more than 12 MiB of output. Its process tree was stopped to protect app storage.\n${sdkSummary}\n\n${output}", "build_output_limit")
            } else if (timedOut) {
                request.onProgress?.invoke(ToolProgressUpdate(progressTitle(task), "Build timed out and its process tree was stopped."))
                ToolResult(false, "Gradle task timed out after ${timeoutSeconds} seconds and its process tree was stopped.\n${sdkSummary}\n\n${output}", "build_timeout")
            } else {
                val code = process.exitValue()
                val elapsed = log?.let { it.lastModified() } ?: 0L
                AppFileLogger.functionEvent(
                    "WorkspaceBuild", "gradle", if (code == 0) "SUCCESS" else "FAILED",
                    "task=$task exitCode=$code outputChars=${output.length}"
                )
                request.onProgress?.invoke(
                    ToolProgressUpdate(
                        title = progressTitle(task),
                        detail = if (code == 0) "Gradle finished successfully inside Ubuntu." else "Gradle ended with exit code $code.",
                        completedUnits = if (code == 0) 100L else null,
                        totalUnits = if (code == 0) 100L else null
                    )
                )
                ToolResult(
                    code == 0,
                    "Project: ${projectPath.ifBlank { "." }}\nTask: $task\nExit code: $code\nRuntime: Ubuntu ARM64 / OpenJDK 21 / Gradle\n${sdkSummary}\n\n${output}",
                    if (code == 0) null else "build_failed"
                )
            }
        } catch (cancelled: CancellationException) {
            activeProcess.get()?.let(::terminateProcessTree)
            throw cancelled
        } catch (error: Exception) {
            ToolResult(false, error.message ?: "Ubuntu Gradle build runner failed.", "build_runner_error")
        } finally {
            process?.let { running ->
                if (running.isAlive) runCatching { terminateProcessTree(running) }
            }
            if (workspaceAccess.hasPendingLocalChanges) {
                runCatching { workspaceAccess.syncToSelected() }
                    .onFailure {
                        AppFileLogger.error(
                            "WorkspaceBuild",
                            "Deferred linked-folder push failed; local changes remain preserved in the mirror.",
                            it
                        )
                    }
            }
            activeProcess.compareAndSet(process, null)
            log?.delete()
        }
    }

    private fun readLogDelta(file: File, offset: Long): Pair<String, Long> = runCatching {
        RandomAccessFile(file, "r").use { reader ->
            val end = reader.length()
            if (end <= offset) return@use "" to offset
            val count = WorkspaceBuildOutputPolicy.nextChunkByteCount(end - offset)
            val bytes = ByteArray(count)
            reader.seek(offset)
            reader.readFully(bytes)
            String(bytes, StandardCharsets.UTF_8) to (offset + count)
        }
    }.getOrDefault("" to offset)

    private fun readLogTail(file: File, maxChars: Int): String {
        if (!file.isFile) return "(no output)"
        return runCatching {
            RandomAccessFile(file, "r").use { reader ->
                val length = reader.length()
                val start = WorkspaceBuildOutputPolicy.tailStart(length, maxChars)
                reader.seek(start)
                val size = (length - start).toInt()
                val bytes = ByteArray(size)
                reader.readFully(bytes)
                String(bytes, StandardCharsets.UTF_8).takeLast(maxChars)
            }
        }.getOrElse { "(unable to read Gradle output: ${it.message ?: "unknown error"})" }
    }

    private fun terminateProcessTree(process: Process) =
        WorkspaceProcessTreeTerminator.terminate(process)

    private fun usesAndroidGradlePlugin(project: File): Boolean {
        val buildScripts = project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
        return buildScripts.any { file ->
            runCatching {
                val script = file.readText()
                script.contains("com.android.application") ||
                    script.contains("com.android.library") ||
                    script.contains("com.android.test") ||
                    script.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }
    }

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies", "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
    }
}
