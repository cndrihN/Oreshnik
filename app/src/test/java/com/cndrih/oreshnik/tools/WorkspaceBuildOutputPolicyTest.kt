package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceBuildOutputPolicyTest {
    @Test
    fun outputLimitIsBoundedAtTwelveMib() {
        assertFalse(WorkspaceBuildOutputPolicy.exceedsOutputLimit(WorkspaceBuildOutputPolicy.MAX_LOG_BYTES))
        assertTrue(WorkspaceBuildOutputPolicy.exceedsOutputLimit(WorkspaceBuildOutputPolicy.MAX_LOG_BYTES + 1L))
    }

    @Test
    fun progressReaderConsumesOnlyBoundedIncrementalChunks() {
        assertEquals(0, WorkspaceBuildOutputPolicy.nextChunkByteCount(-1))
        assertEquals(10, WorkspaceBuildOutputPolicy.nextChunkByteCount(10))
        assertEquals(
            WorkspaceBuildOutputPolicy.LOG_READ_CHUNK_BYTES,
            WorkspaceBuildOutputPolicy.nextChunkByteCount(WorkspaceBuildOutputPolicy.LOG_READ_CHUNK_BYTES.toLong() * 10L)
        )
    }

    @Test
    fun finalTailReadStartsInsideTheBoundedSuffix() {
        assertEquals(0L, WorkspaceBuildOutputPolicy.tailStart(100L, 100))
        assertEquals(1000L, WorkspaceBuildOutputPolicy.tailStart(5000L, 1000))
        assertEquals(5000L, WorkspaceBuildOutputPolicy.tailStart(5000L, 0))
    }
}
