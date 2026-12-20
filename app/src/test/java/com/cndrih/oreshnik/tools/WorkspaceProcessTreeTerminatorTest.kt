package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceProcessTreeTerminatorTest {
    @Test
    fun killTreeScriptRecursivelyFindsDescendantsAndForcesTermination() {
        val script = WorkspaceProcessTreeTerminator.killTreeScript(12345L, "987654")
        assertNotNull(script)
        assertTrue(script!!.contains("collect_tree"))
        assertTrue(script.contains("ps -A -o PID,PPID"))
        assertTrue(script.contains("kill -TERM"))
        assertTrue(script.contains("kill -KILL"))
        assertTrue(script.contains("12345"))
        assertTrue(script.contains("987654"))
        assertTrue(script.contains("/proc/"))
        assertTrue(script.contains("process_start_time"))
        assertTrue(script.contains("printf '%s\\n'"))
        assertFalse(script.contains("printf '%s\\\\n'"))
    }

    @Test
    fun refusesUnsafeOrUnverifiableProcessIdentities() {
        assertNull(WorkspaceProcessTreeTerminator.killTreeScript(0L, "987654"))
        assertNull(WorkspaceProcessTreeTerminator.killTreeScript(1L, "987654"))
        assertNull(WorkspaceProcessTreeTerminator.killTreeScript(-12L, "987654"))
        assertNull(WorkspaceProcessTreeTerminator.killTreeScript(12345L, ""))
        assertNull(WorkspaceProcessTreeTerminator.killTreeScript(12345L, "not-a-start-time"))
    }

    @Test
    fun completedProcessIsNotUsedAsAReusablePidForTreeCleanup() {
        val process = ProcessBuilder("sh", "-c", "exit 23").start()
        assertEquals(23, process.waitFor())

        WorkspaceProcessTreeTerminator.terminate(process)

        assertFalse(process.isAlive)
        assertEquals(23, process.exitValue())
    }
}
