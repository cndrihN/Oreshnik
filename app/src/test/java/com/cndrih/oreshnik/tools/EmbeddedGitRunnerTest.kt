package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun supportsAmendedTrackedCommitsPathRestoreAndBranchStartPoint() {
        val project = temporaryFolder.newFolder("git-command-forms")
        val runner = EmbeddedGitRunner(project)
        assertTrue(runner.execute(listOf("init")).success)
        assertTrue(runner.execute(listOf("config", "user.name", "Oreshnik Test")).success)
        assertTrue(runner.execute(listOf("config", "user.email", "oreshnik@example.test")).success)

        val tracked = project.resolve("tracked.txt")
        tracked.writeText("first")
        assertTrue(runner.execute(listOf("add", "tracked.txt")).success)
        assertTrue(runner.execute(listOf("commit", "-m", "initial")).success)

        tracked.writeText("second")
        val amend = runner.execute(listOf("commit", "-am", "update tracked file"))
        assertTrue(amend.output, amend.success)

        tracked.writeText("unstaged edit")
        val restore = runner.execute(listOf("checkout", "--", "tracked.txt"))
        assertTrue(restore.output, restore.success)
        assertEquals("second", tracked.readText())

        tracked.writeText("staged edit")
        assertTrue(runner.execute(listOf("add", "tracked.txt")).success)
        val resetPath = runner.execute(listOf("reset", "HEAD", "tracked.txt"))
        assertTrue(resetPath.output, resetPath.success)
        val status = runner.execute(listOf("status"))
        assertTrue(status.output.contains("Changes not staged for commit"))

        val branch = runner.execute(listOf("checkout", "-b", "feature", "HEAD"))
        assertTrue(branch.output, branch.success)
        val current = runner.execute(listOf("rev-parse", "--abbrev-ref", "HEAD"))
        assertTrue(current.success)
        assertEquals("feature", current.output.trim())
    }

    @Test
    fun globalGitConfigIsStoredInTheSuppliedPrivateConfigFile() {
        val project = temporaryFolder.newFolder("git-global-config")
        val globalConfig = temporaryFolder.newFile("oreshnik-global.gitconfig")
        val runner = EmbeddedGitRunner(project, globalConfigFile = globalConfig)
        assertTrue(runner.execute(listOf("init")).success)
        val set = runner.execute(listOf("config", "--global", "user.name", "Oreshnik Global"))
        assertTrue(set.output, set.success)
        val get = runner.execute(listOf("config", "--global", "user.name"))
        assertTrue(get.success)
        assertEquals("Oreshnik Global", get.output)
        assertTrue(globalConfig.readText().contains("Oreshnik Global"))

        val tracked = project.resolve("global-user.txt")
        tracked.writeText("global identity")
        assertTrue(runner.execute(listOf("add", "global-user.txt")).success)
        val commit = runner.execute(listOf("commit", "-m", "use global identity"))
        assertTrue(commit.output, commit.success)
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
