package com.cndrih.oreshnik.tools

import android.content.Context
import android.os.Build
import android.system.Os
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
    private val runtimeLauncherBin = File(appContext.cacheDir, "runtime-launcher-bin").apply { mkdirs() }
    private val javaHomeData = File(runtimeRoot, if (Build.SUPPORTED_ABIS.firstOrNull() == "x86_64") "decompilers/java-21-openjdk-x86_64" else "decompilers/java-21-openjdk")
    private val activeProcess = AtomicReference<Process?>(null)
    @Volatile var onProgress: ((String) -> Unit)? = null

    override val descriptor = ToolDescriptor(
        id = "workspace_build",
        name = "Workspace build and test runner",
        description = "Run approved Gradle tasks inside the currently selected Oreshnik project folder (or private sandbox when none is selected). Actions: run. Arguments: project (relative folder, optional) and task (tasks, test, check, build, assembleDebug, assembleRelease). A Gradle wrapper is required. The wrapper runs with the APK-extracted OpenJDK launcher rather than executing a filesDir Java binary. Build scripts execute code, so only run trusted projects.",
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
            require(wrapper.isFile) { "No gradlew wrapper found in this project. Add the Gradle wrapper before running tasks." }
            val wrapperJar = File(project, "gradle/wrapper/gradle-wrapper.jar")
            val wrapperProperties = File(project, "gradle/wrapper/gradle-wrapper.properties")
            require(wrapperJar.isFile && wrapperProperties.isFile) {
                "Gradle wrapper is incomplete. Both gradle/wrapper/gradle-wrapper.jar and gradle-wrapper.properties are required."
            }
            require(File(project, "settings.gradle").exists() || File(project, "settings.gradle.kts").exists() ||
                File(project, "build.gradle").exists() || File(project, "build.gradle.kts").exists()) {
                "No Gradle project settings or build file found"
            }

            // Use the exact APK-extracted Java entrypoint that works around Android's
            // app_data_file execution denial. Do not invoke filesDir/runtimes/.../bin/java.
            val javaInstall = runCatching {
                WorkspaceRuntimeInstaller(appContext).installJavaRuntime("java")
            }.getOrElse { error ->
                throw IllegalStateException(
                    "OpenJDK 21 could not be prepared for Gradle. The build runner requires the APK-extracted launcher in nativeLibraryDir; it will not execute filesDir binaries. " +
                        (error.message ?: error.javaClass.simpleName), error
                )
            }
            val nativeJava = File(appContext.applicationInfo.nativeLibraryDir, "libjava_exec.so")
            require(nativeJava.isFile && nativeJava.canExecute()) {
                "APK-extracted OpenJDK launcher is missing or not executable: ${nativeJava.absolutePath}"
            }
            require(javaHomeData.isDirectory && File(javaHomeData, "lib/server/libjvm.so").isFile &&
                File(javaHomeData, "lib/modules").isFile) {
                "OpenJDK runtime data is incomplete. ${javaInstall}"
            }
            runtimeLauncherBin.mkdirs()
            val javaAlias = File(runtimeLauncherBin, "java")
            if (javaAlias.exists() || runCatching { Os.readlink(javaAlias.absolutePath) }.isSuccess) {
                runCatching { java.nio.file.Files.deleteIfExists(javaAlias.toPath()) }
            }
            runCatching { Os.symlink(nativeJava.absolutePath, javaAlias.absolutePath) }
                .getOrElse { error ->
                    throw IllegalStateException("Could not create the native Java PATH alias: ${error.message}", error)
                }

            // Gradle's wrapper script and daemon expect JAVA_HOME/bin/java as well as PATH.
            // Build a cache-only Java home: its launcher symlink targets nativeLibraryDir, while
            // lib/ points to the read-only JRE data. No ELF file is executed from filesDir.
            val javaHomeAlias = File(appContext.cacheDir, "runtime-java-home")
            val aliasBin = File(javaHomeAlias, "bin")
            aliasBin.mkdirs()
            val javaHomeLauncher = File(aliasBin, "java")
            if (javaHomeLauncher.exists() || runCatching { Os.readlink(javaHomeLauncher.absolutePath) }.isSuccess) {
                runCatching { java.nio.file.Files.deleteIfExists(javaHomeLauncher.toPath()) }
            }
            Os.symlink(nativeJava.absolutePath, javaHomeLauncher.absolutePath)
            val aliasLib = File(javaHomeAlias, "lib")
            val aliasLibIsLink = runCatching { Os.readlink(aliasLib.absolutePath) }.isSuccess
            if (aliasLibIsLink) {
                java.nio.file.Files.deleteIfExists(aliasLib.toPath())
            } else if (aliasLib.exists()) {
                require(aliasLib.deleteRecursively()) { "Could not replace the previous temporary JAVA_HOME/lib alias." }
            }
            Os.symlink(File(javaHomeData, "lib").absolutePath, aliasLib.absolutePath)

            log = File(appContext.cacheDir, "workspace-gradle-${UUID.randomUUID()}.log")
            process = ProcessBuilder("sh", wrapper.absolutePath, task)
                .directory(project)
                .redirectErrorStream(true)
                .redirectOutput(log)
                .apply {
                    environment()["JAVA_HOME"] = javaHomeAlias.absolutePath
                    environment()["PATH"] = listOf(runtimeLauncherBin.path, appContext.applicationInfo.nativeLibraryDir,
                        "/system/bin", "/system/xbin", System.getenv("PATH").orEmpty())
                        .filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
                    environment()["LD_LIBRARY_PATH"] = listOf(appContext.applicationInfo.nativeLibraryDir,
                        File(javaHomeData, "lib").path, File(javaHomeData, "lib/server").path,
                        File(javaHomeData, "lib/jli").path, System.getenv("LD_LIBRARY_PATH").orEmpty())
                        .filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
                    environment()["TMPDIR"] = appContext.cacheDir.absolutePath
                }
                .start()
            activeProcess.set(process)
            var reportedLength = 0L
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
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
            if (timedOut) {
                ToolResult(false, "Gradle task timed out after ${TIMEOUT_SECONDS}s and was stopped.\n\n$output", "build_timeout")
            } else {
                val code = process.exitValue()
                ToolResult(code == 0, "Project: ${projectPath.ifBlank { "." }}\nTask: $task\nExit code: $code\n\n$output",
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

    companion object {
        private val ALLOWED_TASKS = setOf("tasks", "test", "check", "build", "assembleDebug", "assembleRelease")
        private const val TIMEOUT_SECONDS = 180L
        private const val POLL_INTERVAL_MS = 400L
        private const val PROGRESS_CHARS = 4000
        private const val MAX_OUTPUT_CHARS = 48_000
    }
}
