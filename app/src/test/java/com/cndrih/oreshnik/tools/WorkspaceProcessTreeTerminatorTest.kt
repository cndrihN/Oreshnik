package com.cndrih.oreshnik.tools

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceProcessTreeTerminatorTest {
    @Test
    fun killTreeScriptRecursivelyFindsDescendantsAndForcesTermination() {
        val script = WorkspaceProcessTreeTerminator.killTreeScript(12345L)
        assertNotNull(script)
        assertTrue(script!!.contains("collect_tree"))
        assertTrue(script.contains("ps -A -o PID,PPID"))
        assertTrue(script.contains("kill -TERM"))
        assertTrue(script.contains("kill -KILL"))
        assertTrue(script.contains("12345"))
    }

    @Test
    fun refusesUnsafeSystemPids() {
        assertNull(WorkspaceProcessTreeTerminator.killTreeScript(0L))
        assertNull(WorkspaceProcessTreeTerminator.killTreeScript(1L))
        assertNull(WorkspaceProcessTreeTerminator.killTreeScript(-12L))
    }
}
