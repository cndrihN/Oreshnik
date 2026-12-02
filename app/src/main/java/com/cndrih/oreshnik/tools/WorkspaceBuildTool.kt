package com.cndrih.oreshnik.tools

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs a small allow-list of Gradle tasks in a selected project under the private workspace.
 * Project build scripts are executable code, so this tool is opt-in and requires its own grant.
 */
class WorkspaceBuildTool(context: Context, private val workspaceAccess: WorkspaceFolderAccess = WorkspaceFolderAccess(context)) : AgentTool {
    private val appContext = context.applicationContext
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
        description = "Run an allow-listed Gradle task in the selected Android/Gradle project. Arguments: action=diagnose to inspect the local Android build toolchain without running a project; action=run with task (required; tasks, clean, test, testDebugUnitTest, testReleaseUnitTest, check, lint, lintDebug, lintRelease, build, assembleDebug, assembleRelease, bundleDebug, bundleRelease, installDebug, uninstallAll, dependencies, signingReport, sourceSets, connectedDebugAndroidTest), project (optional relative workspace folder), android_sdk (optional absolute SDK root), timeout_seconds (1–900; defaults to 600). Verifies Android/Bionic executable compatibility and required SDK files before Gradle execution. Standard desktop Linux SDK binaries are not assumed runnable on Android. Gradle scripts execute code; run only trusted projects.",
        permissionLabel = "Execute Gradle build scripts and tests inside the selected project folder"
    )

    fun cancel() {
        activeProcess.get()?.let { process ->
            process.destroy()
            if (process.isAlive) process.destroyForcibly()
        }
    }

    override suspend fun execute(request: ToolRequest): ToolResult = withContext(Dispatchers.IO) {
        var log: File? = null
        var process: Process? = null
        try {
            val action = request.arguments["action"].orEmpty().ifBlank { "run" }
            if (action == "diagnose") return@withContext ToolResult(true, diagnoseBuildEnvironment(request.arguments["android_sdk"].orEmpty()))
            require(action == "run") { "Supported actions: diagnose, run" }
            workspaceAccess.syncFromSelected()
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
            require(wrapper.isFile) { "No gradlew wrapper found in this project. Add a Gradle wrapper before running tasks." }
            require(File(project, "settings.gradle").exists() || File(project, "settings.gradle.kts").exists() ||
                File(project, "build.gradle").exists() || File(project, "build.gradle.kts").exists()) {
                "No Gradle project settings or build file found"
            }
            val sdkInspection = inspectAndroidSdk(request.arguments["android_sdk"].orEmpty(), project)
            val androidSdk = sdkInspection.root.takeIf { sdkInspection.ready }
            val jdkReady = isJavaRuntimeReady()
            log = File(appContext.cacheDir, "workspace-gradle-${UUID.randomUUID()}.log")
            val builder = ProcessBuilder("sh", wrapper.absolutePath, task)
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
                }
                if (androidSdk != null) {
                    put("ANDROID_HOME", androidSdk.absolutePath)
                    put("ANDROID_SDK_ROOT", androidSdk.absolutePath)
                    put("PATH", androidSdk.resolve("platform-tools").absolutePath + File.pathSeparator +
                        androidSdk.resolve("cmdline-tools/latest/bin").absolutePath + File.pathSeparator + get("PATH").orEmpty())
                }
            }
            process = builder.start()
            activeProcess.set(process)
            var reportedLength = 0L
            val timeoutSeconds = request.arguments["timeout_seconds"]?.toLongOrNull()?.coerceIn(1, 900) ?: TIMEOUT_SECONDS
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (process.isAlive && System.nanoTime() < deadline) {
                delay(POLL_INTERVAL_MS)
                val currentLength = log.length()
                if (currentLength > reportedLength) {
                    val text = log.readText(Charsets.UTF_8)
                    val delta = text.drop(reportedLength.coerceAtMost(text.length.toLong()).toInt())
                    if (delta.isNotBlank()) onProgress?.invoke(delta.takeLast(PROGRESS_CHARS))
                    reportedLength = currentLength
                }
            }
            val timedOut = process.isAlive
            if (timedOut) cancel()
            val output = if (log.exists()) log.readText(Charsets.UTF_8).takeLast(MAX_OUTPUT_CHARS) else "(no output)"
            workspaceAccess.syncToSelected()
            val environment = "Android build environment: Java=" + (if (jdkReady) "verified Android/Bionic JDK 21" else "bundled JDK not installed/complete") +
                "; Android SDK=" + (androidSdk?.absolutePath ?: "not build-ready") +
                "; SDK diagnostics=" + sdkInspection.summary +
                "; ADB=" + (if (androidSdk?.resolve("platform-tools/adb")?.canExecute() == true) "present (execution depends on Android permissions)" else "not detected")
            if (timedOut) {
                ToolResult(false, "Gradle task timed out after $timeoutSeconds seconds and was stopped.\n$environment\n\n$output", "build_timeout")
            } else {
                val code = process.exitValue()
                ToolResult(code == 0, "Project: ${projectPath.ifBlank { "." }}\nTask: $task\nExit code: $code\n$environment\n\n$output",
                    if (code == 0) null else "build_failed")
            }
        } catch (cancelled: CancellationException) {
            cancel()
            throw cancelled
        } catch (error: Exception) {
            ToolResult(false, error.message ?: "Build runner failed", "build_runner_error")
        } finally {
            activeProcess.compareAndSet(process, null)
            log?.delete()
        }
    }

    private data class AndroidSdkInspection(val root: File?, val buildTools: File?, val ready: Boolean, val summary: String)
    private data class AndroidSdkCandidate(val root: File, val buildTools: File?, val missing: List<String>, val summary: String)

    private fun isJavaRuntimeReady(): Boolean {
        val java = File(javaHome, "bin/java")
        if (!java.isFile || !java.canExecute() || !File(javaHome, "lib/modules").isFile) return false
        return runCatching {
            val process = ProcessBuilder(java.absolutePath, "-version").redirectErrorStream(true).start()
            val completed = process.waitFor(4, TimeUnit.SECONDS)
            if (!completed) process.destroyForcibly()
            completed && process.exitValue() == 0
        }.getOrDefault(false)
    }

    private fun inspectAndroidSdk(requestedPath: String, project: File): AndroidSdkInspection {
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
        val inspected = candidates.mapNotNull { candidate ->
            val sdk = runCatching { candidate.canonicalFile }.getOrNull() ?: return@mapNotNull null
            if (!sdk.isDirectory) return@mapNotNull null
            val platform = sdk.resolve("platforms").listFiles().orEmpty()
                .filter { it.isDirectory && it.name.matches(Regex("android-[0-9]+")) && it.resolve("android.jar").isFile }
                .maxByOrNull { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
            val buildTools = sdk.resolve("build-tools").listFiles().orEmpty()
                .filter { it.isDirectory }
                .maxByOrNull { it.name.split('.').mapNotNull(String::toIntOrNull).firstOrNull() ?: 0 }
            val missing = mutableListOf<String>()
            if (platform == null) missing += "platform android.jar"
            if (buildTools == null) {
                missing += "Build Tools directory"
            } else {
                listOf("aapt2", "aidl", "zipalign", "d8", "apksigner").forEach { name ->
                    val file = buildTools.resolve(name)
                    if (!file.isFile) missing += name
                }
                if (!buildTools.resolve("lib/d8.jar").isFile) missing += "lib/d8.jar"
                if (!buildTools.resolve("lib/apksigner.jar").isFile) missing += "lib/apksigner.jar"
                if (!buildTools.resolve("source.properties").isFile) missing += "Build Tools source.properties"
            }
            val nativeChecks = if (buildTools == null) emptyList() else listOf(
                Triple("aapt2", buildTools.resolve("aapt2"), "version"),
                Triple("aidl", buildTools.resolve("aidl"), "--version"),
                Triple("zipalign", buildTools.resolve("zipalign"), "-h")
            )
            nativeChecks.filter { !canLaunchAndroidExecutable(it.second, it.third) }.forEach {
                missing += it.first + " is not executable on this Android ABI"
            }
            if (buildTools != null) {
                if (!buildTools.resolve("lib/core-lambda-stubs.jar").isFile) missing += "lib/core-lambda-stubs.jar"
                if (!canRunJavaTool(buildTools.resolve("lib/d8.jar"), "com.android.tools.r8.D8", "--version")) {
                    missing += "D8 Java tool cannot run with bundled JDK"
                }
                if (!canRunJavaTool(buildTools.resolve("lib/apksigner.jar"), "com.android.apksigner.ApkSignerTool", "version")) {
                    missing += "apksigner Java tool cannot run with bundled JDK"
                }
            }
            AndroidSdkCandidate(sdk, buildTools, missing, "platform=" + (platform?.name ?: "missing") +
                ", build-tools=" + (buildTools?.name ?: "missing") +
                ", aapt2=" + (buildTools?.resolve("aapt2")?.let { if (canLaunchAndroidExecutable(it, "version")) "runs on Android" else "cannot execute on Android" } ?: "missing"))
        }.distinctBy { it.root.path }
        val ready = inspected.firstOrNull { it.missing.isEmpty() }
        val chosen = ready ?: inspected.firstOrNull()
        val summary = if (chosen == null) {
            "No SDK root found. Expected platforms/<api>/android.jar and a complete Android-compatible Build Tools directory."
        } else {
            (if (ready != null) "ready" else "incomplete/incompatible") + " at " + chosen.root.absolutePath +
                " (" + chosen.summary + "); " +
                if (chosen.missing.isEmpty()) "required files present" else "missing/unusable: " + chosen.missing.joinToString()
        }
        return AndroidSdkInspection(chosen?.root, chosen?.buildTools, ready != null, summary)
    }

    private fun canRunJavaTool(jar: File, mainClass: String, argument: String): Boolean {
        if (!jar.isFile || !isJavaRuntimeReady()) return false
        return runCatching {
            val process = ProcessBuilder(
                File(javaHome, "bin/java").absolutePath, "-cp", jar.absolutePath, mainClass, argument
            ).redirectErrorStream(true).start()
            val completed = process.waitFor(5, TimeUnit.SECONDS)
            if (!completed) process.destroyForcibly()
            completed && process.exitValue() == 0
        }.getOrDefault(false)
    }

    private fun canLaunchAndroidExecutable(executable: File, probeArgument: String): Boolean {
        if (!executable.isFile || !executable.canExecute()) return false
        return runCatching {
            val process = ProcessBuilder(executable.absolutePath, probeArgument)
                .redirectErrorStream(true).start()
            val completed = process.waitFor(3, TimeUnit.SECONDS)
            if (!completed) process.destroyForcibly()
            completed && process.exitValue() in 0..1
        }.getOrDefault(false)
    }

    private fun diagnoseBuildEnvironment(requestedPath: String): String {
        val inspection = inspectAndroidSdk(requestedPath, root)
        val javaReady = isJavaRuntimeReady()
        val gradleCache = File(appContext.filesDir, "gradle-user-home/caches")
        return buildString {
            appendLine("Oreshnik Android build environment report")
            appendLine("Device ABI: " + Build.SUPPORTED_ABIS.joinToString())
            appendLine("Bundled Android/Bionic JDK 21: " + if (javaReady) "verified and executable" else "missing, incomplete, or not executable")
            appendLine("Android SDK: " + inspection.summary)
            appendLine("Build Tools: " + (inspection.buildTools?.absolutePath ?: "not detected"))
            appendLine("Required Build Tools checked: aapt2, aidl, zipalign, d8, apksigner, core-lambda-stubs.jar")
            appendLine("Gradle cache: " + if (gradleCache.isDirectory) "present" else "not populated (first build requires network access)")
            appendLine("Gradle wrapper: downloaded into app-private Gradle home by each project's wrapper; not shipped as a complete APK component")
            appendLine("NDK/CMake/Ninja: not bundled as a complete on-device native toolchain")
            appendLine("Desktop Linux SDK executables are not accepted based on file presence; AAPT2 must launch successfully on Android.")
            appendLine("Result: " + if (javaReady && inspection.ready) "SDK/JDK prerequisites passed; project-specific Gradle, AGP and dependency checks remain necessary." else "Not ready for reliable on-device Android APK builds. Use an Android/Bionic-compatible SDK toolchain or the repository's hosted Android build workflow.")
        }
    }

    companion object {
        private val ALLOWED_TASKS = setOf(
            "tasks", "clean", "test", "testDebugUnitTest", "testReleaseUnitTest", "check",
            "lint", "lintDebug", "lintRelease", "build", "assembleDebug", "assembleRelease",
            "bundleDebug", "bundleRelease", "installDebug", "uninstallAll", "dependencies",
            "signingReport", "sourceSets", "connectedDebugAndroidTest"
        )
        private const val TIMEOUT_SECONDS = 600L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
    }
}
