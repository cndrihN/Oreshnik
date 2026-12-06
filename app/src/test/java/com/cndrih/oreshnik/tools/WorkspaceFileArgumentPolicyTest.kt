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
}
