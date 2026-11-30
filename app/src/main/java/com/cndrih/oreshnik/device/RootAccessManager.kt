package com.cndrih.oreshnik.device

import android.content.Context
import java.util.concurrent.TimeUnit

class RootAccessManager(context: Context) {
    private val prefs = context.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = prefs.getBoolean("root_access_enabled", false)
        set(value) { prefs.edit().putBoolean("root_access_enabled", value).apply() }

    fun checkRoot(): String {
        if (!enabled) return "Root access is disabled in AI-CN settings."
        return runCatching { execute("id", 45000) }.getOrElse { "Root check failed: ${it.message}" }
    }

    suspend fun executeCancellable(command: String, timeoutMs: Long = 30000): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            require(enabled) { "Enable Device Root (SU) in AI-CN settings first." }
            require(command.isNotBlank()) { "Command is empty" }
            require(command.length <= 2000) { "Command is too long" }
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            val cancellation = job?.invokeOnCompletion { cause ->
                if (cause is kotlinx.coroutines.CancellationException) process.destroyForcibly()
            }
            val output = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            synchronized(output) {
                                if (output.length < 24000) output.append(line).append('\n')
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    reader.join(1000)
                    error("Root command timed out after ${timeoutMs}ms")
                }
                reader.join(1500)
                val result = synchronized(output) { output.toString().trim() }
                if (process.exitValue() != 0) error("su exited with code ${process.exitValue()}: ${result.take(3000)}")
                result.ifBlank { "Command completed successfully (no output)." }
            } finally {
                cancellation?.dispose()
                if (process.isAlive) process.destroyForcibly()
                reader.join(500)
            }
        }

    fun execute(command: String, timeoutMs: Long = 30000): String {
        require(enabled) { "Enable Device Root (SU) in AI-CN settings first." }
        require(command.isNotBlank()) { "Command is empty" }
        require(command.length <= 2000) { "Command is too long" }
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.take(300).forEach { line ->
                        synchronized(output) {
                            if (output.length < 24000) output.append(line).append('\n')
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            reader.join(1000)
            error("Root command timed out after ${timeoutMs}ms")
        }
        reader.join(1500)
        val result = synchronized(output) { output.toString().trim() }
        if (process.exitValue() != 0) error("su exited with code ${process.exitValue()}: ${result.take(3000)}")
        return result.ifBlank { "Command completed successfully (no output)." }
    }
}
