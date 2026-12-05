package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicBoolean

class EmbeddedGitRunnerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun cancelledGitCommandDoesNotStart() {
        val project = temporaryFolder.newFolder("project")
        val result = EmbeddedGitRunner(project, AtomicBoolean(true)).execute(listOf("init"))
        assertFalse(result.success)
        assertEquals("git_execution_cancelled", result.errorCode)
        assertFalse(project.resolve(".git").exists())
    }

    @Test
    fun localGitCommandsRemainAvailableWithoutCancellation() {
        val project = temporaryFolder.newFolder("local-git")
        val init = EmbeddedGitRunner(project).execute(listOf("init"))
        assertEquals(true, init.success)
        val status = EmbeddedGitRunner(project).execute(listOf("status"))
        assertEquals(true, status.success)
        assertEquals(true, status.output.contains("Working tree clean"))
    }
}
