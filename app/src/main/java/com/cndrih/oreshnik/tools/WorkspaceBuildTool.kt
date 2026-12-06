package com.cndrih.oreshnik.tools

import android.content.Context
import com.cndrih.oreshnik.OreshnikApplication
import com.cndrih.oreshnik.data.AdaptiveResourceManager
import android.os.Build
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
 * Runs a small allow-list of Gradle tasks in a selected project under the private workspace.
 * Project build scripts are executable code, so this tool is opt-in and requires its own grant.
 */
class WorkspaceBuildTool(context: Context, private val workspaceAccess: WorkspaceFolderAccess = WorkspaceFolderAccess(context)) : AgentTool {
    private val appContext = context.applicationContext
    private val resourceManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        (appContext as? OreshnikApplication)?.adaptiveResourceManager ?: AdaptiveResourceManager(appContext)
    }
    private val root = workspaceAccess.root
    private val runtimeRoot = File(appContext.filesDir, "runtimes")
    private val javaHome = File(runtimeRoot, if (Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        "decompilers/java-21-openjdk-x86_64" else "decompilers/java-21-openjdk")
    private val gradleHome = File(appContext.filesDir, "gradle-user-home").apply { mkdirs() }
    private val activeProcess = AtomicReference<Process?>(null)
    @Volatile var onProgress: ((String) -> Unit)? = null

    override val descriptor = ToolDescriptor(
        id = "workspace_build",
        name = "Workspace build and test runner",
        description = "Run an allow-listed Gradle task in the selected Android/Gradle project. Arguments: task (required; tasks, clean, test, testDebugUnitTest, testReleaseUnitTest, check, lint, lintDebug, lintRelease, build, assembleDebug, assembleRelease, bundleDebug, bundleRelease, dependencies, signingReport, sourceSets), project (optional relative workspace folder), android_sdk (optional absolute SDK root), timeout_seconds (1–900; defaults to 600). Uses the bundled Android/Bionic OpenJDK 21 runtime, Eclipse ECJ 3.46.100 Java compiler, and Oreshnik's app-managed Android SDK (platforms 35/36, Bionic AAPT2/AIDL/zipalign, D8 and apksigner) when installed. Java/Kotlin Android projects are supported on-device. Oreshnik's native C/C++ components and Android command-line tool bundles are cross-compiled in GitHub Actions with the official Android NDK r30 (30.0.16248370) for arm64-v8a and x86_64. The Linux-host NDK compiler/CMake executables are not runnable as Android/Bionic apps, so arbitrary externalNativeBuild/ndk-build workspace projects must use the desktop CI builder. Gradle scripts execute code; run only trusted projects.",
        permissionLabel = "Execute Gradle build scripts and tests inside the selected project folder"
    )

    fun cancel() {
        activeProcess.get()?.let(::terminateProcessTree)
    }

    override suspend fun execute(request: ToolRequest): ToolResult = withContext(Dispatchers.IO) {
        var log: File? = null
        var process: Process? = null
        var gradleInitScript: File? = null
        try {
            workspaceAccess.syncFromSelected()
            require(request.arguments["action"].orEmpty().ifBlank { "run" } == "run") { "Supported action: run" }
            val task = request.arguments["task"].orEmpty().ifBlank { "tasks" }
            require(task in ALLOWED_TASKS) { "Task is not allowed. Choose: ${ALLOWED_TASKS.joinToString()}" }
            val projectPath = request.arguments["project"].orEmpty().trim()
            val base = root.canonicalFile
            val project = if (projectPath.isBlank()) base else File(base, projectPath).canonicalFile
            require(project.path == base.path || project.path.startsWith(base.path + File.separator)) {
                "Project path escapes the workspace"
            }
            require(project.isDirectory) { "Project directory does not exist" }
            val wrapper = File(project, "gradlew").canonicalFile
            require(wrapper.path.startsWith(base.path + File.separator) || wrapper.parentFile == base) {
                "Gradle wrapper resolves outside the workspace"
            }
            val hasGradleDefinition = listOf(
                "settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts"
            ).any { File(project, it).isFile }
            WorkspaceBuildValidation.missingPrerequisiteMessage(
                projectPath.ifBlank { "The selected workspace folder" },
                hasGradleDefinition,
                wrapper.isFile
            )?.let { message ->
                return@withContext ToolResult(false, message, "not_a_gradle_project_or_wrapper_missing")
            }
            val androidSdk = findAndroidSdk(request.arguments["android_sdk"].orEmpty(), project)
            if (androidSdk == null && usesAndroidGradlePlugin(project)) {
                return@withContext ToolResult(
                    false,
                    "The app-managed Android SDK is not installed or failed verification. Open Settings > Android build environment and install/repair Android platforms 35/36 and Build Tools 36.0.0 before building this Android project.",
                    "android_sdk_missing"
                )
            }
            if (androidSdk != null && usesNativeNdkBuild(project)) {
                return@withContext ToolResult(
                    false,
                    "This project uses C/C++ externalNativeBuild or ndk-build. Oreshnik's on-device SDK contains Android/Bionic resource, AIDL, DEX and signing tools, but not a runnable Android NDK Clang/CMake host toolchain. Use the GitHub Actions/desktop CI build runner for this project.",
                    "native_ndk_unavailable"
                )
            }
            val nativeJava = File(appContext.applicationInfo.nativeLibraryDir, "libjava_exec.so")
            val jdkReady = File(javaHome, "bin/java").isFile &&
                File(javaHome, "lib/modules").isFile && nativeJava.isFile && nativeJava.canExecute()
            if (androidSdk != null && !jdkReady) {
                return@withContext ToolResult(
                    false,
                    "The Android SDK is installed, but the bundled Android Java 21 runtime is missing or incomplete. Run Oreshnik's bundled workspace runtime repair before building.",
                    "android_java_runtime_missing"
                )
            }
            log = File(appContext.cacheDir, "workspace-gradle-${UUID.randomUUID()}.log")
            // Always disable the daemon: it outlives this task's timeout/cancellation window.
            val gradleCommand = mutableListOf("sh", wrapper.absolutePath, "--no-daemon")
            if (androidSdk != null) {
                val javacLauncher = File(appContext.applicationInfo.nativeLibraryDir, "libexec_android_javac.so")
                require(javacLauncher.isFile && javacLauncher.canExecute()) {
                    "The APK is missing the Android/Bionic javac launcher required for Java-source Android projects."
                }
                require(File(androidSdk, "build-tools/36.0.0/lib/ecj.jar").isFile) {
                    "The app-managed SDK is missing the Eclipse Java compiler (ECJ). Repair Android build environment in Settings."
                }
                gradleInitScript = File(appContext.cacheDir, "oreshnik-android-sdk-java-compiler.init.gradle").apply {
                    writeText(
                        "allprojects {\n" +
                            "  tasks.withType(org.gradle.api.tasks.compile.JavaCompile).configureEach {\n" +
                            "    options.fork = true\n" +
                            "    options.forkOptions.executable = \"${javacLauncher.absolutePath}\"\n" +
                            "  }\n" +
                            "}\n"
                    )
                }
                gradleCommand += listOf("--init-script", gradleInitScript!!.absolutePath)
            }
            gradleCommand += task
            val builder = ProcessBuilder(gradleCommand)
                .directory(project)
                .redirectErrorStream(true)
                .redirectOutput(log)
            builder.environment().apply {
                put("HOME", File(appContext.filesDir, "runtime-home").absolutePath)
                put("GRADLE_USER_HOME", gradleHome.absolutePath)
                put("ANDROID_USER_HOME", File(appContext.filesDir, ".android").apply { mkdirs() }.absolutePath)
                if (jdkReady) {
                    put("JAVA_HOME", javaHome.absolutePath)
                    put("PATH", javaHome.resolve("bin").absolutePath + File.pathSeparator +
                        appContext.applicationInfo.nativeLibraryDir + File.pathSeparator + get("PATH").orEmpty())
                    put("LD_LIBRARY_PATH", listOf(
                        appContext.applicationInfo.nativeLibraryDir,
                        javaHome.resolve("lib").absolutePath,
                        javaHome.resolve("lib/server").absolutePath,
                        javaHome.resolve("lib/jli").absolutePath,
                        get("LD_LIBRARY_PATH").orEmpty()
                    ).filter { it.isNotBlank() }.joinToString(File.pathSeparator))
                    put("TMPDIR", appContext.cacheDir.absolutePath)
                }
                if (androidSdk != null) {
                    AndroidSdkManager(appContext).configureGradleAapt2()
                    put("ANDROID_HOME", androidSdk.absolutePath)
                    put("ANDROID_SDK_ROOT", androidSdk.absolutePath)
                    put("ANDROID_USER_HOME", File(appContext.filesDir, ".android").apply { mkdirs() }.absolutePath)
                    put("PATH", androidSdk.resolve("build-tools/36.0.0").absolutePath + File.pathSeparator +
                        androidSdk.resolve("platform-tools").absolutePath + File.pathSeparator +
                        appContext.applicationInfo.nativeLibraryDir + File.pathSeparator + get("PATH").orEmpty())
                }
            }
            resourceManager.configureChildProcess(builder.environment(), "gradle", gradleCommand, forceHeavyTask = true)
            request.onProgress?.invoke(ToolProgressUpdate(progressTitle(task), "Starting Gradle · " + task, newOperation = true))
            // Gradle can mutate build outputs before the final sync call. Persist the guard before
            // launch so exceptions/cancellation cannot make the next pre-build pull destructive.
            workspaceAccess.markLocalChangesPending()
            process = builder.start()
            request.onProgress?.invoke(ToolProgressUpdate(progressTitle(task), "Gradle is preparing project tasks…"))
            activeProcess.set(process)
            var reportedLength = 0L
            var outputLimitExceeded = false
            val timeoutSeconds = request.arguments["timeout_seconds"]?.toLongOrNull()?.coerceIn(1, 900) ?: TIMEOUT_SECONDS
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (process.isAlive && System.nanoTime() < deadline) {
                delay(POLL_INTERVAL_MS)
                if (log.length() > MAX_LOG_BYTES) {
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
                            detail = taskLine?.let { "Gradle task " + it } ?: "Gradle is processing project tasks…",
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
            val environment = "Android build environment: Java=" + (if (jdkReady) javaHome.absolutePath else "bundled Java 21 runtime not installed/complete") +
                "; Android SDK=" + (androidSdk?.absolutePath ?: "not detected (Android Gradle Plugin builds will fail until an SDK is installed or configured)") +
                "; ADB=" + (if (androidSdk?.resolve("platform-tools/adb")?.isFile == true) "available" else "not detected")
            if (outputLimitExceeded) {
                request.onProgress?.invoke(ToolProgressUpdate(progressTitle(task), "Build stopped after exceeding the 12 MiB output safety limit."))
                ToolResult(false, "Gradle produced more than 12 MiB of output. The process tree was stopped to protect app storage.\n$environment\n\n$output", "build_output_limit")
            } else if (timedOut) {
                request.onProgress?.invoke(ToolProgressUpdate(progressTitle(task), "Build timed out and its process tree was stopped."))
                ToolResult(false, "Gradle task timed out after $timeoutSeconds seconds and its process tree was stopped.\n$environment\n\n$output", "build_timeout")
            } else {
                val code = process.exitValue()
                request.onProgress?.invoke(
                    ToolProgressUpdate(
                        title = progressTitle(task),
                        detail = if (code == 0) "Gradle finished successfully." else "Gradle ended with exit code " + code + ".",
                        completedUnits = if (code == 0) 100L else null,
                        totalUnits = if (code == 0) 100L else null
                    )
                )
                ToolResult(code == 0, "Project: ${projectPath.ifBlank { "." }}\nTask: $task\nExit code: $code\n$environment\n\n$output",
                    if (code == 0) null else "build_failed")
            }
        } catch (cancelled: CancellationException) {
            activeProcess.get()?.let(::terminateProcessTree)
            throw cancelled
        } catch (error: Exception) {
            ToolResult(false, error.message ?: "Build runner failed", "build_runner_error")
        } finally {
            activeProcess.compareAndSet(process, null)
            log?.delete()
            gradleInitScript?.delete()
        }
    }

    /** Read only newly appended bytes; never reload the whole Gradle log during polling. */
    private fun readLogDelta(file: File, offset: Long): Pair<String, Long> = runCatching {
        RandomAccessFile(file, "r").use { reader ->
            val end = reader.length()
            if (end <= offset) return@use "" to offset
            val count = (end - offset).coerceAtMost(LOG_READ_CHUNK_BYTES).toInt()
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
                val start = (length - maxChars.toLong() * 4L).coerceAtLeast(0L)
                reader.seek(start)
                val size = (length - start).toInt()
                val bytes = ByteArray(size)
                reader.readFully(bytes)
                String(bytes, StandardCharsets.UTF_8).takeLast(maxChars)
            }
        }.getOrElse { "(unable to read Gradle output: ${it.message})" }
    }

    /**
     * Gradle wrappers spawn a JVM child. First try ProcessHandle where the Android runtime
     * exposes it; otherwise use this app's own UID to walk /proc-visible PID/PPID pairs and
     * terminate descendants. The fallback does not require root and stays within this process UID.
     */
    private fun terminateProcessTree(process: Process) {
        if (!process.isAlive) return
        val pid = processPid(process)
        if (pid != null && pid > 1L) {
            val shellDollar = 36.toChar().toString()
            val script = """
                kill_tree() {
                  parent="@@DOLLAR@@1"
                  for child in @@DOLLAR@@(ps -A -o PID,PPID 2>/dev/null | awk -v p="@@DOLLAR@@parent" 'NR > 1 && @@DOLLAR@@2 == p { print @@DOLLAR@@1 }'); do
                    kill_tree "@@DOLLAR@@child"
                  done
                  kill -TERM "@@DOLLAR@@parent" 2>/dev/null || true
                }
                kill_tree @@PID@@
                sleep 0.2
                kill -KILL @@PID@@ 2>/dev/null || true
            """.trimIndent()
                .replace("@@DOLLAR@@", shellDollar)
                .replace("@@PID@@", pid.toString())
            runCatching {
                val killer = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) killer.destroyForcibly()
            }
        }

        // ProcessHandle is an additional fast path on newer Android runtimes. It is deliberately
        // optional: the PID/PPID walker above is the fallback for older Android libcore.
        fun destroyDescendants(force: Boolean) {
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(process)
                val stream = handle.javaClass.getMethod("descendants").invoke(handle) as? java.util.stream.Stream<*>
                    ?: return
                try {
                    val iterator = stream.iterator()
                    val descendants = mutableListOf<Any>()
                    while (iterator.hasNext()) iterator.next()?.let(descendants::add)
                    descendants.asReversed().forEach { child ->
                        child.javaClass.getMethod(if (force) "destroyForcibly" else "destroy").invoke(child)
                    }
                } finally {
                    stream.close()
                }
            }
        }
        destroyDescendants(false)
        process.destroy()
        runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        if (process.isAlive) {
            destroyDescendants(true)
            process.destroyForcibly()
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
    }

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()


    private fun findAndroidSdk(requestedPath: String, project: File): File? {
        AndroidSdkManager(appContext).status()
        val candidates = buildList {
            if (requestedPath.isNotBlank()) add(File(requestedPath))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(appContext.filesDir, "android-sdk"))
            appContext.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(root, ".android-sdk"))
            add(File(project, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        return candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
    }

    private fun gradleBuildScripts(project: File): List<File> =
        project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
            .toList()

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    private fun usesNativeNdkBuild(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                Regex("externalNativeBuild|ndkBuild", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            }.getOrDefault(false)
        }

    private fun usesAndroidGradlePlugin(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                val text = file.readText()
                text.contains("com.android.application") ||
                    text.contains("com.android.library") ||
                    text.contains("com.android.test") ||
                    text.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies",
            "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
        private const val MAX_LOG_BYTES = 12L * 1024L * 1024L
        private const val LOG_READ_CHUNK_BYTES = 32 * 1024
    }
}
}1"
                  for child in ${'
            runCatching {
                val killer = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) killer.destroyForcibly()
            }
        }

        // ProcessHandle is an additional fast path on newer Android runtimes. It is deliberately
        // optional: the PID/PPID walker above is the fallback for older Android libcore.
        fun destroyDescendants(force: Boolean) {
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(process)
                val stream = handle.javaClass.getMethod("descendants").invoke(handle) as? java.util.stream.Stream<*>
                    ?: return
                try {
                    val iterator = stream.iterator()
                    val descendants = mutableListOf<Any>()
                    while (iterator.hasNext()) iterator.next()?.let(descendants::add)
                    descendants.asReversed().forEach { child ->
                        child.javaClass.getMethod(if (force) "destroyForcibly" else "destroy").invoke(child)
                    }
                } finally {
                    stream.close()
                }
            }
        }
        destroyDescendants(false)
        process.destroy()
        runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        if (process.isAlive) {
            destroyDescendants(true)
            process.destroyForcibly()
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
    }

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()


    private fun findAndroidSdk(requestedPath: String, project: File): File? {
        AndroidSdkManager(appContext).status()
        val candidates = buildList {
            if (requestedPath.isNotBlank()) add(File(requestedPath))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(appContext.filesDir, "android-sdk"))
            appContext.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(root, ".android-sdk"))
            add(File(project, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        return candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
    }

    private fun gradleBuildScripts(project: File): List<File> =
        project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
            .toList()

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    private fun usesNativeNdkBuild(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                Regex("externalNativeBuild|ndkBuild", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            }.getOrDefault(false)
        }

    private fun usesAndroidGradlePlugin(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                val text = file.readText()
                text.contains("com.android.application") ||
                    text.contains("com.android.library") ||
                    text.contains("com.android.test") ||
                    text.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies",
            "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
        private const val MAX_LOG_BYTES = 12L * 1024L * 1024L
        private const val LOG_READ_CHUNK_BYTES = 32 * 1024
    }
}
}(ps -A -o PID,PPID 2>/dev/null | awk -v p="${'
            runCatching {
                val killer = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) killer.destroyForcibly()
            }
        }

        // ProcessHandle is an additional fast path on newer Android runtimes. It is deliberately
        // optional: the PID/PPID walker above is the fallback for older Android libcore.
        fun destroyDescendants(force: Boolean) {
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(process)
                val stream = handle.javaClass.getMethod("descendants").invoke(handle) as? java.util.stream.Stream<*>
                    ?: return
                try {
                    val iterator = stream.iterator()
                    val descendants = mutableListOf<Any>()
                    while (iterator.hasNext()) iterator.next()?.let(descendants::add)
                    descendants.asReversed().forEach { child ->
                        child.javaClass.getMethod(if (force) "destroyForcibly" else "destroy").invoke(child)
                    }
                } finally {
                    stream.close()
                }
            }
        }
        destroyDescendants(false)
        process.destroy()
        runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        if (process.isAlive) {
            destroyDescendants(true)
            process.destroyForcibly()
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
    }

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()


    private fun findAndroidSdk(requestedPath: String, project: File): File? {
        AndroidSdkManager(appContext).status()
        val candidates = buildList {
            if (requestedPath.isNotBlank()) add(File(requestedPath))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(appContext.filesDir, "android-sdk"))
            appContext.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(root, ".android-sdk"))
            add(File(project, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        return candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
    }

    private fun gradleBuildScripts(project: File): List<File> =
        project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
            .toList()

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    private fun usesNativeNdkBuild(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                Regex("externalNativeBuild|ndkBuild", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            }.getOrDefault(false)
        }

    private fun usesAndroidGradlePlugin(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                val text = file.readText()
                text.contains("com.android.application") ||
                    text.contains("com.android.library") ||
                    text.contains("com.android.test") ||
                    text.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies",
            "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
        private const val MAX_LOG_BYTES = 12L * 1024L * 1024L
        private const val LOG_READ_CHUNK_BYTES = 32 * 1024
    }
}
}parent" 'NR > 1 && ${'
            runCatching {
                val killer = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) killer.destroyForcibly()
            }
        }

        // ProcessHandle is an additional fast path on newer Android runtimes. It is deliberately
        // optional: the PID/PPID walker above is the fallback for older Android libcore.
        fun destroyDescendants(force: Boolean) {
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(process)
                val stream = handle.javaClass.getMethod("descendants").invoke(handle) as? java.util.stream.Stream<*>
                    ?: return
                try {
                    val iterator = stream.iterator()
                    val descendants = mutableListOf<Any>()
                    while (iterator.hasNext()) iterator.next()?.let(descendants::add)
                    descendants.asReversed().forEach { child ->
                        child.javaClass.getMethod(if (force) "destroyForcibly" else "destroy").invoke(child)
                    }
                } finally {
                    stream.close()
                }
            }
        }
        destroyDescendants(false)
        process.destroy()
        runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        if (process.isAlive) {
            destroyDescendants(true)
            process.destroyForcibly()
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
    }

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()


    private fun findAndroidSdk(requestedPath: String, project: File): File? {
        AndroidSdkManager(appContext).status()
        val candidates = buildList {
            if (requestedPath.isNotBlank()) add(File(requestedPath))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(appContext.filesDir, "android-sdk"))
            appContext.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(root, ".android-sdk"))
            add(File(project, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        return candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
    }

    private fun gradleBuildScripts(project: File): List<File> =
        project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
            .toList()

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    private fun usesNativeNdkBuild(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                Regex("externalNativeBuild|ndkBuild", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            }.getOrDefault(false)
        }

    private fun usesAndroidGradlePlugin(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                val text = file.readText()
                text.contains("com.android.application") ||
                    text.contains("com.android.library") ||
                    text.contains("com.android.test") ||
                    text.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies",
            "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
        private const val MAX_LOG_BYTES = 12L * 1024L * 1024L
        private const val LOG_READ_CHUNK_BYTES = 32 * 1024
    }
}
}2 == p { print ${'
            runCatching {
                val killer = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) killer.destroyForcibly()
            }
        }

        // ProcessHandle is an additional fast path on newer Android runtimes. It is deliberately
        // optional: the PID/PPID walker above is the fallback for older Android libcore.
        fun destroyDescendants(force: Boolean) {
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(process)
                val stream = handle.javaClass.getMethod("descendants").invoke(handle) as? java.util.stream.Stream<*>
                    ?: return
                try {
                    val iterator = stream.iterator()
                    val descendants = mutableListOf<Any>()
                    while (iterator.hasNext()) iterator.next()?.let(descendants::add)
                    descendants.asReversed().forEach { child ->
                        child.javaClass.getMethod(if (force) "destroyForcibly" else "destroy").invoke(child)
                    }
                } finally {
                    stream.close()
                }
            }
        }
        destroyDescendants(false)
        process.destroy()
        runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        if (process.isAlive) {
            destroyDescendants(true)
            process.destroyForcibly()
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
    }

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()


    private fun findAndroidSdk(requestedPath: String, project: File): File? {
        AndroidSdkManager(appContext).status()
        val candidates = buildList {
            if (requestedPath.isNotBlank()) add(File(requestedPath))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(appContext.filesDir, "android-sdk"))
            appContext.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(root, ".android-sdk"))
            add(File(project, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        return candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
    }

    private fun gradleBuildScripts(project: File): List<File> =
        project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
            .toList()

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    private fun usesNativeNdkBuild(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                Regex("externalNativeBuild|ndkBuild", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            }.getOrDefault(false)
        }

    private fun usesAndroidGradlePlugin(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                val text = file.readText()
                text.contains("com.android.application") ||
                    text.contains("com.android.library") ||
                    text.contains("com.android.test") ||
                    text.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies",
            "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
        private const val MAX_LOG_BYTES = 12L * 1024L * 1024L
        private const val LOG_READ_CHUNK_BYTES = 32 * 1024
    }
}
}1 }'); do
                    kill_tree "${'
            runCatching {
                val killer = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) killer.destroyForcibly()
            }
        }

        // ProcessHandle is an additional fast path on newer Android runtimes. It is deliberately
        // optional: the PID/PPID walker above is the fallback for older Android libcore.
        fun destroyDescendants(force: Boolean) {
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(process)
                val stream = handle.javaClass.getMethod("descendants").invoke(handle) as? java.util.stream.Stream<*>
                    ?: return
                try {
                    val iterator = stream.iterator()
                    val descendants = mutableListOf<Any>()
                    while (iterator.hasNext()) iterator.next()?.let(descendants::add)
                    descendants.asReversed().forEach { child ->
                        child.javaClass.getMethod(if (force) "destroyForcibly" else "destroy").invoke(child)
                    }
                } finally {
                    stream.close()
                }
            }
        }
        destroyDescendants(false)
        process.destroy()
        runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        if (process.isAlive) {
            destroyDescendants(true)
            process.destroyForcibly()
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
    }

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()


    private fun findAndroidSdk(requestedPath: String, project: File): File? {
        AndroidSdkManager(appContext).status()
        val candidates = buildList {
            if (requestedPath.isNotBlank()) add(File(requestedPath))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(appContext.filesDir, "android-sdk"))
            appContext.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(root, ".android-sdk"))
            add(File(project, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        return candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
    }

    private fun gradleBuildScripts(project: File): List<File> =
        project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
            .toList()

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    private fun usesNativeNdkBuild(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                Regex("externalNativeBuild|ndkBuild", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            }.getOrDefault(false)
        }

    private fun usesAndroidGradlePlugin(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                val text = file.readText()
                text.contains("com.android.application") ||
                    text.contains("com.android.library") ||
                    text.contains("com.android.test") ||
                    text.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies",
            "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
        private const val MAX_LOG_BYTES = 12L * 1024L * 1024L
        private const val LOG_READ_CHUNK_BYTES = 32 * 1024
    }
}
}child"
                  done
                  kill -TERM "${'
            runCatching {
                val killer = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) killer.destroyForcibly()
            }
        }

        // ProcessHandle is an additional fast path on newer Android runtimes. It is deliberately
        // optional: the PID/PPID walker above is the fallback for older Android libcore.
        fun destroyDescendants(force: Boolean) {
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(process)
                val stream = handle.javaClass.getMethod("descendants").invoke(handle) as? java.util.stream.Stream<*>
                    ?: return
                try {
                    val iterator = stream.iterator()
                    val descendants = mutableListOf<Any>()
                    while (iterator.hasNext()) iterator.next()?.let(descendants::add)
                    descendants.asReversed().forEach { child ->
                        child.javaClass.getMethod(if (force) "destroyForcibly" else "destroy").invoke(child)
                    }
                } finally {
                    stream.close()
                }
            }
        }
        destroyDescendants(false)
        process.destroy()
        runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        if (process.isAlive) {
            destroyDescendants(true)
            process.destroyForcibly()
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
    }

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()


    private fun findAndroidSdk(requestedPath: String, project: File): File? {
        AndroidSdkManager(appContext).status()
        val candidates = buildList {
            if (requestedPath.isNotBlank()) add(File(requestedPath))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(appContext.filesDir, "android-sdk"))
            appContext.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(root, ".android-sdk"))
            add(File(project, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        return candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
    }

    private fun gradleBuildScripts(project: File): List<File> =
        project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
            .toList()

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    private fun usesNativeNdkBuild(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                Regex("externalNativeBuild|ndkBuild", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            }.getOrDefault(false)
        }

    private fun usesAndroidGradlePlugin(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                val text = file.readText()
                text.contains("com.android.application") ||
                    text.contains("com.android.library") ||
                    text.contains("com.android.test") ||
                    text.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies",
            "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
        private const val MAX_LOG_BYTES = 12L * 1024L * 1024L
        private const val LOG_READ_CHUNK_BYTES = 32 * 1024
    }
}
}parent" 2>/dev/null || true
                }
                kill_tree $pid
                sleep 0.2
                kill -KILL $pid 2>/dev/null || true
            """.trimIndent()
            runCatching {
                val killer = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) killer.destroyForcibly()
            }
        }

        // ProcessHandle is an additional fast path on newer Android runtimes. It is deliberately
        // optional: the PID/PPID walker above is the fallback for older Android libcore.
        fun destroyDescendants(force: Boolean) {
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(process)
                val stream = handle.javaClass.getMethod("descendants").invoke(handle) as? java.util.stream.Stream<*>
                    ?: return
                try {
                    val iterator = stream.iterator()
                    val descendants = mutableListOf<Any>()
                    while (iterator.hasNext()) iterator.next()?.let(descendants::add)
                    descendants.asReversed().forEach { child ->
                        child.javaClass.getMethod(if (force) "destroyForcibly" else "destroy").invoke(child)
                    }
                } finally {
                    stream.close()
                }
            }
        }
        destroyDescendants(false)
        process.destroy()
        runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        if (process.isAlive) {
            destroyDescendants(true)
            process.destroyForcibly()
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
    }

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()


    private fun findAndroidSdk(requestedPath: String, project: File): File? {
        AndroidSdkManager(appContext).status()
        val candidates = buildList {
            if (requestedPath.isNotBlank()) add(File(requestedPath))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(appContext.filesDir, "android-sdk"))
            appContext.getExternalFilesDir(null)?.let { add(File(it, "android-sdk")) }
            add(File(root, ".android-sdk"))
            add(File(project, ".android-sdk"))
            add(File("/sdcard/Android", "Sdk"))
            add(File("/storage/emulated/0/Android", "Sdk"))
            add(File("/opt/android-sdk"))
            add(File("/usr/local/lib/android/sdk"))
        }
        return candidates.asSequence().mapNotNull { candidate ->
            runCatching { candidate.canonicalFile }.getOrNull()
        }.distinctBy { it.path }.firstOrNull { sdk ->
            AndroidSdkManager.isCompleteSdk(sdk)
        }
    }

    private fun gradleBuildScripts(project: File): List<File> =
        project.walkTopDown().maxDepth(4)
            .filter { it.isFile && (it.name == "build.gradle" || it.name == "build.gradle.kts") }
            .toList()

    private fun progressTitle(task: String): String = when {
        task.startsWith("assemble", true) || task.startsWith("bundle", true) -> "Packaging Android application"
        task.equals("build", true) -> "Building project"
        task.startsWith("test", true) -> "Running project tests"
        task.startsWith("lint", true) || task.equals("check", true) -> "Checking project"
        task.equals("clean", true) -> "Cleaning build outputs"
        task.equals("dependencies", true) -> "Resolving project dependencies"
        else -> "Running Gradle task"
    }

    private fun usesNativeNdkBuild(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                Regex("externalNativeBuild|ndkBuild", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            }.getOrDefault(false)
        }

    private fun usesAndroidGradlePlugin(project: File): Boolean =
        gradleBuildScripts(project).any { file ->
            runCatching {
                val text = file.readText()
                text.contains("com.android.application") ||
                    text.contains("com.android.library") ||
                    text.contains("com.android.test") ||
                    text.contains("com.android.tools.build:gradle")
            }.getOrDefault(false)
        }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "dependencies",
            "signingReport", "sourceSets"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
        private const val MAX_LOG_BYTES = 12L * 1024L * 1024L
        private const val LOG_READ_CHUNK_BYTES = 32 * 1024
    }
}
