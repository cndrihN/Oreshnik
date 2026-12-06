package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceFileRequestGuardTest {
    @Test
    fun rejectsMissingContentForWriteBeforeDispatch() {
        assertEquals(
            true,
            WorkspaceFileRequestGuard.missingContentError("write", false)?.contains("requires a string 'content' field")
        )
    }

    @Test
    fun rejectsNonStringContentForStagedWrite() {
        assertEquals(
            true,
            WorkspaceFileRequestGuard.missingContentError("stage_write", false)?.contains("No file operation was dispatched")
        )
    }

    @Test
    fun acceptsEmptyContentAsAValidZeroByteFile() {
        assertNull(WorkspaceFileRequestGuard.missingContentError("write", true))
    }

    @Test
    fun nonWriteActionsDoNotNeedContentAtTheDispatcher() {
        listOf("list", "read", "mkdir", "delete", "changes").forEach { action ->
            assertNull(WorkspaceFileRequestGuard.missingContentError(action, false))
        }
    }
}
