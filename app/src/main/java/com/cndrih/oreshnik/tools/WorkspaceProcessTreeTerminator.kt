package com.cndrih.oreshnik.tools

import java.util.concurrent.TimeUnit

internal object WorkspaceProcessTreeTerminator {
    internal fun killTreeScript(pid: Long): String? {
        if (pid <= 1L) return null
        return """
            collect_tree() {
                parent="${'$'}1"
                for child in ${'$'}(ps -A -o PID,PPID 2>/dev/null | awk -v p="${'$'}parent" 'NR > 1 && ${'$'}2 == p { print ${'$'}1 }'); do
                    collect_tree "${'$'}child"
                done
                printf '%s\n' "${'$'}parent"
            }
            targets="${'$'}(collect_tree $pid)"
            for target in ${'$'}targets; do
                kill -TERM "${'$'}target" 2>/dev/null || true
            done
            sleep 0.2
            for target in ${'$'}targets; do
                kill -KILL "${'$'}target" 2>/dev/null || true
            done
        """.trimIndent()
    }

    /** Request cancellation without blocking an Activity/UI callback. Worker cleanup calls terminate() synchronously. */
    fun requestTermination(process: Process) {
        if (!process.isAlive) return
        Thread({ terminate(process) }, "oreshnik-process-tree-cancel").apply {
            isDaemon = true
            start()
        }
    }

    fun terminate(process: Process) {
        val pid = processPid(process)
        val script = pid?.let(::killTreeScript)
        if (script != null) {
            runCatching {
                val killer = ProcessBuilder("/system/bin/sh", "-c", script)
                    .redirectErrorStream(true)
                    .start()
                if (!killer.waitFor(2, TimeUnit.SECONDS)) {
                    killer.destroyForcibly()
                    killer.waitFor(500, TimeUnit.MILLISECONDS)
                }
            }
        }
        if (process.isAlive) {
            runCatching { process.destroy() }
            runCatching { process.waitFor(750, TimeUnit.MILLISECONDS) }
        }
        if (process.isAlive) {
            runCatching { process.destroyForcibly() }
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
}