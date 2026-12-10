package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceFileArgumentPolicyTest {
    @Test
    fun writeRequiresContentBeforeApproval() {
        assertTrue(WorkspaceFileArgumentPolicy.isMissingRequiredContent("write", null))
        assertTrue(WorkspaceFileArgumentPolicy.isMissingRequiredContent("stage_write", null))
        assertFalse(WorkspaceFileArgumentPolicy.isMissingRequiredContent("write", ""))
        assertFalse(WorkspaceFileArgumentPolicy.isMissingRequiredContent("write", "source"))
    }

    @Test
    fun readOnlyAndOtherActionsDoNotRequireContent() {
        assertFalse(WorkspaceFileArgumentPolicy.isMissingRequiredContent("list", null))
        assertFalse(WorkspaceFileArgumentPolicy.isMissingRequiredContent("read", null))
        assertFalse(WorkspaceFileArgumentPolicy.isMissingRequiredContent("delete", null))
        assertFalse(WorkspaceFileArgumentPolicy.isMissingRequiredContent(null, null))
    }

    @Test
    fun nonStringContentIsRejectedForMutations() {
        assertTrue(WorkspaceFileArgumentPolicy.isMissingRequiredContent("write", 42))
        assertTrue(WorkspaceFileArgumentPolicy.isMissingRequiredContent("stage_write", false))
    }

    @Test
    fun fileActionsRequireANonBlankWorkspaceRelativePath() {
        listOf("read", "write", "mkdir", "delete", "stage_write", "stage_delete").forEach { action ->
            assertTrue("$action should reject a missing path",
                WorkspaceFileArgumentPolicy.isMissingRequiredPath(action, null))
            assertTrue("$action should reject a blank path",
                WorkspaceFileArgumentPolicy.isMissingRequiredPath(action, "  "))
            assertFalse("$action should accept a path",
                WorkspaceFileArgumentPolicy.isMissingRequiredPath(action, "src/Main.kt"))
        }
    }

    @Test
    fun rootAndChangeSetActionsMayOmitPath() {
        listOf("list", "changes", "discard_changes").forEach { action ->
            assertFalse("$action may omit path",
                WorkspaceFileArgumentPolicy.isMissingRequiredPath(action, null))
        }
    }

    @Test
    fun pathActionMatchingIsCaseAndWhitespaceInsensitive() {
        assertTrue(WorkspaceFileArgumentPolicy.isMissingRequiredPath(" READ ", ""))
        assertFalse(WorkspaceFileArgumentPolicy.isMissingRequiredPath(" LIST ", null))
    }
}
