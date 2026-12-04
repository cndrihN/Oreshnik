package com.cndrih.oreshnik.device

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

class RootAccessManager(context: Context) {
    private val prefs = context.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = prefs.getBoolean("root_access_enabled", false)
        set(value) { prefs.edit().putBoolean("root_access_enabled", value).apply() }

    fun checkRoot(): String {
        if (!enabled) return "Root access is disabled in Oreshnik settings."
        return runCatching { execute("id", 45000) }.getOrElse {
            AppFileLogger.error("RootAccess", "Root availability check failed.", it)
            "Root check failed: ${it.message}"
        }
    }

    suspend fun executeCancellable(
        command: String,
        timeoutMs: Long = 30000,
        sensitiveOutput: Boolean = false
    ): String =
        withContext(Dispatchers.IO) {
            try {
                require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
                require(command.isNotBlank()) { "Command is empty." }
                require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }
                val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
                // A one-shot su -c command is non-interactive. Close stdin so commands that
                // read from standard input receive EOF instead of hanging until the timeout.
                runCatching { process.outputStream.close() }
                val stopping = AtomicBoolean(false)
                val job = currentCoroutineContext()[Job]
                val cancellation = job?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        stopping.set(true)
                        process.destroyForcibly()
                    }
                }
                val output = StringBuilder()
                val reader = Thread {
                    runCatching {
                        process.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                synchronized(output) {
                                    if (output.length < 32000) output.append(line).append('\n')
                                }
                            }
                        }
                    }.onFailure {
                        // Destroying su on timeout/cancel closes its pipe on this reader thread.
                        // That IOException is expected and should not be reported as a second failure.
                        if (!stopping.get()) AppFileLogger.warn("RootAccess", "Could not read root command output.", it)
                    }
                }.apply { isDaemon = true; start() }
                try {
                    if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                        stopping.set(true)
                        process.destroyForcibly()
                        reader.join(1000)
                        error("Root command timed out after ${timeoutMs}ms.")
                    }
                    reader.join(1500)
                    val result = synchronized(output) { output.toString().trim() }
                    if (process.exitValue() != 0) {
                        error("su exited with code ${process.exitValue()}: ${result.take(3000)}")
                    }
                    result.ifBlank { "Command completed successfully (no output)." }
                } finally {
                    cancellation?.dispose()
                    if (process.isAlive) {
                        stopping.set(true)
                        process.destroyForcibly()
                    }
                    reader.join(500)
                }
            } catch (cancelled: CancellationException) {
                AppFileLogger.warn("RootAccess", "Root command was cancelled.")
                throw cancelled
            } catch (error: Exception) {
                if (sensitiveOutput) {
                    AppFileLogger.warn("RootAccess", "Sensitive root command failed (${error.javaClass.simpleName}); command output was not written to diagnostics.")
                } else {
                    AppFileLogger.error("RootAccess", "Cancellable root command failed.", error)
                }
                throw error
            }
        }

    /**
     * Run a multi-line root script through the root shell's stdin instead of embedding the
     * entire script in the `su -c` command string. This avoids su implementations that
     * mis-parse long/multi-line command arguments and preserves the script's exit status.
     */
    suspend fun executeScriptCancellable(
        script: String,
        timeoutMs: Long = 30000,
        sensitiveOutput: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
        require(script.isNotBlank()) { "Root script is empty." }
        require(script.length <= 32000) { "Root script is too long (32,000 character safety limit)." }
        val process = ProcessBuilder("su", "-c", "/system/bin/sh")
            .redirectErrorStream(true)
            .start()
        val job = currentCoroutineContext()[Job]
        val cancellation = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) process.destroyForcibly()
        }
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            if (output.length < 32000) output.append(line).append(System.lineSeparator())
                        }
                    }
                }
            }.onFailure {
                AppFileLogger.warn("RootAccess", "Could not read root script output.", it)
            }
        }.apply { isDaemon = true; start() }
        try {
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(script)
                writer.newLine()
                writer.flush()
            }
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                reader.join(1000)
                error("Root script timed out after ${timeoutMs}ms.")
            }
            reader.join(1500)
            val result = synchronized(output) { output.toString().trim() }
            if (process.exitValue() != 0) {
                error("Root script exited with code ${process.exitValue()}: ${result.take(3000)}")
            }
            result.ifBlank { "Command completed successfully (no output)." }
        } catch (cancelled: CancellationException) {
            AppFileLogger.warn("RootAccess", "Root script was cancelled.")
            throw cancelled
        } catch (error: Exception) {
            if (sensitiveOutput) {
                AppFileLogger.warn("RootAccess", "Sensitive root script failed (${error.javaClass.simpleName}); output was not written to diagnostics.")
            } else {
                AppFileLogger.error("RootAccess", "Cancellable root script failed.", error)
            }
            throw error
        } finally {
            cancellation?.dispose()
            if (process.isAlive) process.destroyForcibly()
            reader.join(500)
        }
    }

    fun execute(command: String, timeoutMs: Long = 30000): String {
        try {
            require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
            require(command.isNotBlank()) { "Command is empty." }
            require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            // Match executeCancellable: standalone commands must not inherit an open stdin pipe.
            runCatching { process.outputStream.close() }
            val output = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.take(300).forEach { line ->
                            synchronized(output) {
                                if (output.length < 32000) output.append(line).append('\n')
                            }
                        }
                    }
                }.onFailure {
                    AppFileLogger.warn("RootAccess", "Could not read blocking root command output.", it)
                }
            }.apply { isDaemon = true; start() }
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                reader.join(1000)
                error("Root command timed out after ${timeoutMs}ms.")
            }
            reader.join(1500)
            val result = synchronized(output) { output.toString().trim() }
            if (process.exitValue() != 0) {
                error("su exited with code ${process.exitValue()}: ${result.take(3000)}")
            }
            return result.ifBlank { "Command completed successfully (no output)." }
        } catch (error: Exception) {
            AppFileLogger.error("RootAccess", "Blocking root command failed.", error)
            throw error
        }
    }
}
