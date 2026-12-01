package com.cndrih.oreshnik.device

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import java.util.concurrent.TimeUnit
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
                                    if (output.length < 32000) output.append(line).append('\n')
                                }
                            }
                        }
                    }.onFailure {
                        AppFileLogger.warn("RootAccess", "Could not read root command output.", it)
                    }
                }.apply { isDaemon = true; start() }
                try {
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
                    result.ifBlank { "Command completed successfully (no output)." }
                } finally {
                    cancellation?.dispose()
                    if (process.isAlive) process.destroyForcibly()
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
     * Read-only diagnostics for the app-private runtime directory. This deliberately does not
     * change SELinux mode, mount flags, system paths, or project files.
     */
    suspend fun inspectRuntimeDirectory(
        target: java.io.File,
        nativeLibraryDirectory: java.io.File,
        appPid: Int
    ): String {
        val canonical = target.canonicalFile
        val nativeCanonical = nativeLibraryDirectory.canonicalFile
        require(canonical.isDirectory) { "Runtime directory does not exist: ${canonical.absolutePath}" }
        require(nativeCanonical.isDirectory) { "Native library directory does not exist: ${nativeCanonical.absolutePath}" }
        require(appPid > 0) { "Invalid Oreshnik process ID." }
        val quoted = "'" + canonical.absolutePath.replace("'", "'\\''") + "'"
        val nativeQuoted = "'" + nativeCanonical.absolutePath.replace("'", "'\\''") + "'"
        val command = """
            echo '=== root identity ==='
            id
            echo '=== SELinux mode ==='
            (getenforce 2>/dev/null || cat /sys/fs/selinux/enforce 2>/dev/null || echo unavailable)
            echo '=== Oreshnik app process SELinux context ==='
            (cat /proc/$appPid/attr/current 2>/dev/null || echo unavailable)
            echo '=== root helper SELinux context ==='
            (cat /proc/self/attr/current 2>/dev/null || echo unavailable)
            echo '=== app-private runtime ownership and labels ==='
            ls -ldZ $quoted 2>&1
            stat -c 'uid=%u gid=%g mode=%a type=%F path=%n' $quoted 2>&1
            echo '=== APK-extracted native library directory ==='
            ls -ldZ $nativeQuoted 2>&1
            echo '=== OpenJDK native launcher ==='
            ls -lZ $nativeQuoted/libjava_exec.so 2>&1
            stat -c 'uid=%u gid=%g mode=%a type=%F path=%n' $nativeQuoted/libjava_exec.so 2>&1
            (file $nativeQuoted/libjava_exec.so 2>/dev/null || echo 'file utility unavailable')
            echo '=== mount containing private runtime directory ==='
            awk -v p=$quoted 'BEGIN { best=0 } { m=$2; if ((m=="/" || p==m || index(p,m "/")==1) && length(m)>best) { best=length(m); line=$0 } } END { if (best) print line; else print "mount entry unavailable" }' /proc/mounts
            echo '=== mount containing native library directory ==='
            awk -v p=$nativeQuoted 'BEGIN { best=0 } { m=$2; if ((m=="/" || p==m || index(p,m "/")==1) && length(m)>best) { best=length(m); line=$0 } } END { if (best) print line; else print "mount entry unavailable" }' /proc/mounts
            echo '=== noexec mounts (context only) ==='
            grep -F 'noexec' /proc/mounts | head -20
        """.trimIndent()
        return executeCancellable(command, 20000)
    }

    /**
     * Restore ownership and owner access only beneath Oreshnik's private runtime directory.
     * Re-enable execute only for files directly inside known runtime bin folders; APK-extracted
     * native executables are deliberately untouched and must be repaired by APK reinstall.
     * SELinux remains enforcing; restorecon is limited to this private directory.
     */
    suspend fun repairRuntimeDirectory(target: java.io.File, expectedUid: Int, expectedGid: Int): String {
        require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
        val canonical = target.canonicalFile
        require(canonical.isDirectory) { "Runtime directory does not exist: ${canonical.absolutePath}" }
        require(expectedUid > 0 && expectedGid > 0) { "Invalid app UID/GID." }
        val quoted = "'" + canonical.absolutePath.replace("'", "'\\''") + "'"
        val command = """
            test "$(id -u)" = 0 || { echo 'SU did not grant UID 0'; exit 41; }
            chown -R $expectedUid:$expectedGid -- $quoted || exit $?
            chmod -R u+rwX -- $quoted || exit $?
            # Restore execute permission only within known runtime bin folders. APK-native
            # executables are outside this tree and must be re-extracted, not chmodded here.
            for bin in $quoted/network/bin $quoted/security-tools/bin $quoted/security-tools/rizin/bin $quoted/kotlin/kotlinc/bin $quoted/python/bin $quoted/php/bin $quoted/composer/bin $quoted/radare2/bin; do
                [ -d "${'$'}bin" ] || continue
                for executable in "${'$'}bin"/*; do
                    [ -f "${'$'}executable" ] || continue
                    chmod u+x "${'$'}executable" || exit $?
                done
            done
            if command -v restorecon >/dev/null 2>&1; then restorecon -RF $quoted || exit $?; fi
            stat -c 'uid=%u gid=%g mode=%a path=%n' $quoted
            echo 'Runtime directory ownership, owner permissions and known runtime launcher bits repaired; SELinux mode unchanged. APK-native executables were not modified.'
        """.trimIndent()
        return executeCancellable(command, 60000)
    }

    fun execute(command: String, timeoutMs: Long = 30000): String {
        try {
            require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
            require(command.isNotBlank()) { "Command is empty." }
            require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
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
}bin" ] || continue
                for executable in "${'
            if command -v restorecon >/dev/null 2>&1; then restorecon -RF $quoted || exit $?; fi
            stat -c 'uid=%u gid=%g mode=%a path=%n' $quoted
            echo 'Runtime directory ownership, owner permissions and known runtime launcher bits repaired; SELinux mode unchanged. APK-native executables were not modified.'
        """.trimIndent()
        return executeCancellable(command, 60000)
    }

    fun execute(command: String, timeoutMs: Long = 30000): String {
        try {
            require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
            require(command.isNotBlank()) { "Command is empty." }
            require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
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
}bin"/*; do
                    [ -f "${'
            if command -v restorecon >/dev/null 2>&1; then restorecon -RF $quoted || exit $?; fi
            stat -c 'uid=%u gid=%g mode=%a path=%n' $quoted
            echo 'Runtime directory ownership, owner permissions and known runtime launcher bits repaired; SELinux mode unchanged. APK-native executables were not modified.'
        """.trimIndent()
        return executeCancellable(command, 60000)
    }

    fun execute(command: String, timeoutMs: Long = 30000): String {
        try {
            require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
            require(command.isNotBlank()) { "Command is empty." }
            require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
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
}executable" ] || continue
                    chmod u+x "${'
            if command -v restorecon >/dev/null 2>&1; then restorecon -RF $quoted || exit $?; fi
            stat -c 'uid=%u gid=%g mode=%a path=%n' $quoted
            echo 'Runtime directory ownership, owner permissions and known runtime launcher bits repaired; SELinux mode unchanged. APK-native executables were not modified.'
        """.trimIndent()
        return executeCancellable(command, 60000)
    }

    fun execute(command: String, timeoutMs: Long = 30000): String {
        try {
            require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
            require(command.isNotBlank()) { "Command is empty." }
            require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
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
}executable" || exit $?
                done
            done
            if command -v restorecon >/dev/null 2>&1; then restorecon -RF $quoted || exit $?; fi
            stat -c 'uid=%u gid=%g mode=%a path=%n' $quoted
            echo 'Runtime directory ownership, owner permissions and known runtime launcher bits repaired; SELinux mode unchanged. APK-native executables were not modified.'
        """.trimIndent()
        return executeCancellable(command, 60000)
    }

    fun execute(command: String, timeoutMs: Long = 30000): String {
        try {
            require(enabled) { "Enable Device Root (SU) in Oreshnik settings first." }
            require(command.isNotBlank()) { "Command is empty." }
            require(command.length <= 8000) { "Command is too long (8,000 character safety limit)." }
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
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
