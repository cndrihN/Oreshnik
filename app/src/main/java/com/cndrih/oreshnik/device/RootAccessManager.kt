package com.cndrih.oreshnik.device

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import java.util.concurrent.TimeUnit
import java.io.BufferedReader
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

class RootAccessManager(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = prefs.getBoolean("root_access_enabled", false)
        set(value) { prefs.edit().putBoolean("root_access_enabled", value).apply() }

    suspend fun checkRoot(): String = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext "Root access is disabled in Oreshnik settings."
        runCatching { execute("id", 8000) }.getOrElse {
            AppFileLogger.error("RootAccess", "Root availability check failed.", it)
            "Root check failed: " + (it.message ?: "unknown error")
        }
    }

    suspend fun executeCancellable(
        command: String,
        timeoutMs: Long = 30000,
        sensitiveOutput: Boolean = false,
        maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS
    ): String = withContext(Dispatchers.IO) {
        require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
        require(command.isNotBlank()) { "Command is empty." }
        require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }
        require(maxOutputChars in 1024..MAX_CAPTURE_OUTPUT_CHARS) {
            "Root output capture limit must be between 1 KiB and 2 MiB."
        }

        val process = startRootShell()
        val stopping = AtomicBoolean(false)
        val shellPid = AtomicReference<Int?>(null)
        val output = StringBuilder()
        val reader = startOutputReader(process, output, shellPid, stopping, "root command", maxOutputChars)
        val job = currentCoroutineContext()[Job]
        val cancellation = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                stopping.set(true)
                terminateProcessTree(process, shellPid.get())
            }
        }
        try {
            writeRootScript(process, command)
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                stopping.set(true)
                terminateProcessTree(process, shellPid.get())
                reader.join(1000)
                throw IllegalStateException("Root command timed out after " + timeoutMs + "ms.")
            }
            reader.join(1500)
            val result = synchronized(output) { output.toString().trim() }
            if (process.exitValue() != 0) {
                throw IllegalStateException("su exited with code " + process.exitValue() + ": " + result.take(3000))
            }
            result.ifBlank { "Command completed successfully (no output)." }
        } catch (cancelled: CancellationException) {
            stopping.set(true)
            terminateProcessTree(process, shellPid.get())
            AppFileLogger.warn("RootAccess", "Root command was cancelled.")
            throw cancelled
        } catch (error: Exception) {
            if (sensitiveOutput) {
                AppFileLogger.warn("RootAccess", "Sensitive root command failed (" + error.javaClass.simpleName + "); command output was not written to diagnostics.")
            } else {
                AppFileLogger.error("RootAccess", "Cancellable root command failed.", error)
            }
            throw error
        } finally {
            cancellation?.dispose()
            if (process.isAlive) {
                stopping.set(true)
                terminateProcessTree(process, shellPid.get())
            }
            reader.join(500)
        }
    }

    /**
     * Run a multi-line script via stdin. The wrapper reports its root-shell PID so cancellation
     * can terminate descendants as well as the su process that owns the pipe.
     */
    suspend fun executeScriptCancellable(
        script: String,
        timeoutMs: Long = 30000,
        sensitiveOutput: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
        require(script.isNotBlank()) { "Root script is empty." }
        require(script.length <= 32000) { "Root script is too long (32,000 character safety limit)." }

        val process = startRootShell()
        val stopping = AtomicBoolean(false)
        val shellPid = AtomicReference<Int?>(null)
        val output = StringBuilder()
        val reader = startOutputReader(process, output, shellPid, stopping, "root script")
        val job = currentCoroutineContext()[Job]
        val cancellation = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                stopping.set(true)
                terminateProcessTree(process, shellPid.get())
            }
        }
        try {
            writeRootScript(process, script)
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                stopping.set(true)
                terminateProcessTree(process, shellPid.get())
                reader.join(1000)
                throw IllegalStateException("Root script timed out after " + timeoutMs + "ms.")
            }
            reader.join(1500)
            val result = synchronized(output) { output.toString().trim() }
            if (process.exitValue() != 0) {
                throw IllegalStateException("Root script exited with code " + process.exitValue() + ": " + result.take(3000))
            }
            result.ifBlank { "Command completed successfully (no output)." }
        } catch (cancelled: CancellationException) {
            stopping.set(true)
            terminateProcessTree(process, shellPid.get())
            AppFileLogger.warn("RootAccess", "Root script was cancelled.")
            throw cancelled
        } catch (error: Exception) {
            if (sensitiveOutput) {
                AppFileLogger.warn("RootAccess", "Sensitive root script failed (" + error.javaClass.simpleName + "); output was not written to diagnostics.")
            } else {
                AppFileLogger.error("RootAccess", "Cancellable root script failed.", error)
            }
            throw error
        } finally {
            cancellation?.dispose()
            if (process.isAlive) {
                stopping.set(true)
                terminateProcessTree(process, shellPid.get())
            }
            reader.join(500)
        }
    }

    fun execute(command: String, timeoutMs: Long = 30000): String {
        try {
            require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
            require(command.isNotBlank()) { "Command is empty." }
            require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }

            val process = startRootShell()
            val stopping = AtomicBoolean(false)
            val shellPid = AtomicReference<Int?>(null)
            val output = StringBuilder()
            val reader = startOutputReader(process, output, shellPid, stopping, "blocking root command")
            try {
                writeRootScript(process, command)
                if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    stopping.set(true)
                    terminateProcessTree(process, shellPid.get())
                    reader.join(1000)
                    throw IllegalStateException("Root command timed out after " + timeoutMs + "ms.")
                }
                reader.join(1500)
                val result = synchronized(output) { output.toString().trim() }
                if (process.exitValue() != 0) {
                    throw IllegalStateException("su exited with code " + process.exitValue() + ": " + result.take(3000))
                }
                return result.ifBlank { "Command completed successfully (no output)." }
            } finally {
                if (process.isAlive) {
                    stopping.set(true)
                    terminateProcessTree(process, shellPid.get())
                }
                reader.join(500)
            }
        } catch (error: Exception) {
            AppFileLogger.error("RootAccess", "Blocking root command failed.", error)
            throw error
        }
    }

    private fun startRootShell(): Process =
        ProcessBuilder("su", "-c", "/system/bin/sh").redirectErrorStream(true).start()

    private fun writeRootScript(process: Process, script: String) {
        process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.write("echo " + ROOT_PID_PREFIX + "\$\$")
            writer.newLine()
            writer.write(script)
            writer.newLine()
            writer.write("exit \$?")
            writer.newLine()
        }
    }

    private fun startOutputReader(
        process: Process,
        output: StringBuilder,
        shellPid: AtomicReference<Int?>,
        stopping: AtomicBoolean,
        label: String,
        maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS
    ): Thread = Thread {
        val truncationReported = AtomicBoolean(false)
        fun appendBounded(chars: CharArray, count: Int) {
            synchronized(output) {
                val remaining = (maxOutputChars - output.length).coerceAtLeast(0)
                if (remaining > 0) output.append(chars, 0, minOf(remaining, count))
                if (count > remaining && truncationReported.compareAndSet(false, true)) {
                    output.append("\\n[ROOT OUTPUT TRUNCATED at ")
                        .append(maxOutputChars).append(" characters]\\n")
                }
            }
        }
        runCatching {
            // writeRootScript always emits the PID marker as the first short line. After it,
            // stream raw character chunks rather than readLine(): uiautomator emits one very
            // long XML line, and readLine would allocate the entire hierarchy before capping it.
            process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val firstLine = reader.readLine()
                if (firstLine != null) {
                    if (firstLine.startsWith(ROOT_PID_PREFIX)) {
                        firstLine.removePrefix(ROOT_PID_PREFIX).toIntOrNull()
                            ?.takeIf { it > 1 }?.let(shellPid::set)
                    } else {
                        appendBounded((firstLine + "\\n").toCharArray(), firstLine.length + 1)
                    }
                }
                val buffer = CharArray(8192)
                while (true) {
                    val count = reader.read(buffer, 0, buffer.size)
                    if (count < 0) break
                    if (count > 0) appendBounded(buffer, count)
                }
            }
        }.onFailure {
            if (!stopping.get()) AppFileLogger.warn("RootAccess", "Could not read " + label + " output.", it)
        }

    }.apply { isDaemon = true; name = "oreshnik-root-output"; start() }

    /**
     * su can own a root shell that launches commands as descendants. Use a separate bounded
     * root request to terminate that tree (children first), then forcibly close the su pipe.
     */
    private fun terminateProcessTree(process: Process, shellPid: Int?) {
        if (shellPid != null && shellPid > 1) {
            val killTreeScript = listOf(
                "kill_tree() {",
                "  parent=\"\$1\"",
                "  for child in \$(/system/bin/ps -A -o PID,PPID 2>/dev/null | /system/bin/awk -v p=\"\$parent\" 'NR > 1 && \$2 == p { print \$1 }'); do",
                "    kill_tree \"\$child\"",
                "  done",
                "  /system/bin/kill -TERM \"\$parent\" 2>/dev/null || true",
                "}",
                "kill_tree " + shellPid,
                "/system/bin/sleep 0.2",
                "/system/bin/kill -KILL " + shellPid + " 2>/dev/null || true"
            ).joinToString("\n")
            runCatching {
                val killer = ProcessBuilder("su", "-c", killTreeScript).redirectErrorStream(true).start()
                runCatching { killer.outputStream.close() }
                if (!killer.waitFor(1200, TimeUnit.MILLISECONDS)) killer.destroyForcibly()
            }.onFailure {
                AppFileLogger.warn("RootAccess", "Could not terminate the root command child tree.", it)
            }
        }
        runCatching { process.destroy() }
        runCatching {
            if (!process.waitFor(300, TimeUnit.MILLISECONDS)) process.destroyForcibly()
            process.waitFor(300, TimeUnit.MILLISECONDS)
        }
    }

    private companion object {
        const val ROOT_PID_PREFIX = "__ORESHNIK_ROOT_PID__="
        const val DEFAULT_MAX_OUTPUT_CHARS = 32_000
        const val MAX_CAPTURE_OUTPUT_CHARS = 2 * 1024 * 1024
    }
}
