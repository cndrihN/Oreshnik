package com.cndrih.oreshnik.agents

import org.junit.Assert.assertEquals
import org.junit.Test

class RepeatedToolFailureGuardTest {
    @Test
    fun stopsOnlyAfterThreeConsecutiveIdenticalFailures() {
        val guard = RepeatedToolFailureGuard()
        val error = "Tool error: This direct command request is missing its command field."

        assertEquals(1, guard.recordFailure("workspace_command", error))
        assertEquals(2, guard.recordFailure("workspace_command", error))
        assertEquals(3, guard.recordFailure("workspace_command", error))
    }

    @Test
    fun aDifferentFailureStartsANewSequence() {
        val guard = RepeatedToolFailureGuard()
        assertEquals(1, guard.recordFailure("workspace_command", "missing command"))
        assertEquals(1, guard.recordFailure("workspace_command", "runtime missing"))
        assertEquals(2, guard.recordFailure("workspace_command", "runtime missing"))
    }

    @Test
    fun toolNamesAreComparedCaseInsensitivelyAndWhitespaceIsNormalized() {
        val guard = RepeatedToolFailureGuard()
        assertEquals(1, guard.recordFailure("Workspace_Command", "Tool error:   missing command"))
        assertEquals(2, guard.recordFailure("workspace_command", "Tool error: missing   command"))
    }

    @Test
    fun resetBreaksTheConsecutiveFailureSequence() {
        val guard = RepeatedToolFailureGuard()
        assertEquals(1, guard.recordFailure("browser_use", "Tab not ready"))
        guard.reset()
        assertEquals(1, guard.recordFailure("browser_use", "Tab not ready"))
    }

    @Test
    fun blankFailuresDoNotTripTheGuard() {
        val guard = RepeatedToolFailureGuard()
        assertEquals(0, guard.recordFailure("workspace_command", " "))
        assertEquals(1, guard.recordFailure("workspace_command", "missing command"))
    }

    @Test
    fun stableErrorCodesGroupFailuresWithDifferentDiagnosticDetails() {
        val guard = RepeatedToolFailureGuard()
        assertEquals(1, guard.recordFailure("workspace_command", "PHP failed at /one/file.php:10", "php_execution_failed"))
        assertEquals(2, guard.recordFailure("workspace_command", "PHP failed at /two/file.php:22", "php_execution_failed"))
        assertEquals(3, guard.recordFailure("workspace_command", "PHP failed at /three/file.php:31", "php_execution_failed"))
    }

    @Test
    fun genericCommandFailuresStillCompareTheirMessages() {
        val guard = RepeatedToolFailureGuard()
        assertEquals(1, guard.recordFailure("workspace_command", "npm exited with code 139", "command_failed"))
        assertEquals(1, guard.recordFailure("workspace_command", "bash exited with code 127", "command_failed"))
        assertEquals(2, guard.recordFailure("workspace_command", "bash exited with code 127", "command_failed"))
    }
}
