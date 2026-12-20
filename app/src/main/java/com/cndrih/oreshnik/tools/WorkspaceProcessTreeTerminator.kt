package com.cndrih.oreshnik.tools

import java.io.File
import java.util.concurrent.TimeUnit

internal object WorkspaceProcessTreeTerminator {
    /**
     * Build a descendant cleanup script bound to the original process identity.
     *
     * A completed Process still exposes its old PID. That PID can be reused before
     * cleanup runs, so checking only the numeric PID can kill an unrelated process
     * tree (including a long-lived Ubuntu desktop session).
     */
    internal fun killTreeScript(pid: Long, expectedStartTimeTicks: String): String? {
        if (pid <= 1L || !expectedStartTimeTicks.matches(Regex("^[0-9]+$"))) return null
        return """
            process_start_time() {
                stat_line="${'$'}(cat "/proc/${'$'}1/stat" 2>/dev/null)" || return 1
                # comm is parenthesized and may contain spaces; strip through its final ") ".
                stat_tail="${'$'}{stat_line##*) }"
                set -- ${'$'}stat_tail
                # The remaining fields start at stat field 3; starttime is field 22.
                [ "${'$'}#" -ge 20 ] || return 1
                printf '%s\\n' "${'$'}{20}"
            }

            leader_pid="$pid"
            expected_start_time="$expectedStartTimeTicks"
            current_start_time="${'$'}(process_start_time "${'$'}leader_pid")" || exit 0
            [ "${'$'}current_start_time" = "${'$'}expected_start_time" ] || exit 0

            collect_tree() {
                parent="${'$'}1"
                for child in ${'$'}(ps -A -o PID,PPID 2>/dev/null | awk -v p="${'$'}parent" 'NR > 1 && ${'$'}2 == p { print ${'$'}1 }'); do
                    collect_tree "${'$'}child"
                done
                printf '%s\\n' "${'$'}parent"
            }

            targets="${'$'}(collect_tree "${'$'}leader_pid")"
            current_start_time="${'$'}(process_start_time "${'$'}leader_pid")" || exit 0
            [ "${'$'}current_start_time" = "${'$'}expected_start_time" ] || exit 0

            for target in ${'$'}targets; do
                current_start_time="${'$'}(process_start_time "${'$'}leader_pid")" || exit 0
                [ "${'$'}current_start_time" = "${'$'}expected_start_time" ] || exit 0
                kill -TERM "${'$'}target" 2>/dev/null || true
            done

            sleep 0.2
            current_start_time="${'$'}(process_start_time "${'$'}leader_pid")" || exit 0
            [ "${'$'}current_start_time" = "${'$'}expected_start_time" ] || exit 0
            for target in ${'$'}targets; do
                current_start_time="${'$'}(process_start_time "${'$'}leader_pid")" || exit 0
                [ "${'$'}current_start_time" = "${'$'}expected_start_time" ] || exit 0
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
        // The command runner calls this from finally even after a successful exit.
        // Never run a PID-based cleanup script for an already completed Process.
        if (!process.isAlive) return

        val pid = processPid(process)
        val startTimeTicks = pid?.let(::processStartTimeTicks)
        if (pid != null && startTimeTicks != null) {
            val script = killTreeScript(pid, startTimeTicks)
            if (script != null && process.isAlive) {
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

    private fun processStartTimeTicks(pid: Long): String? = runCatching {
        val stat = File("/proc/$pid/stat").readText()
        // comm is enclosed in parentheses and can itself contain whitespace or ')'.
        val fieldsAfterComm = stat.substring(stat.lastIndexOf(") ") + 2).trim().split(Regex("\\\\s+"))
        // The first remaining field is stat field 3 (state); starttime is field 22.
        fieldsAfterComm.getOrNull(19)?.takeIf { it.matches(Regex("^[0-9]+$")) }
    }.getOrNull()

    private fun processPid(process: Process): Long? = runCatching {
        (Process::class.java.getMethod("pid").invoke(process) as Number).toLong()
    }.recoverCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(process) as Number).toLong()
    }.getOrNull()
}