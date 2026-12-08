package com.cndrih.oreshnik.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomStoreMirrorTest {
    @Test
    fun acceptsOnlyExactContiguousPositionsWhenPayloadCountIsKnown() {
        assertTrue(hasCompleteNormalizedMessagePositions(listOf(0, 1, 2, 3), 4))
        assertTrue(hasCompleteNormalizedMessagePositions(emptyList(), 0))
        assertFalse(hasCompleteNormalizedMessagePositions(listOf(0, 1, 3), 3))
        assertFalse(hasCompleteNormalizedMessagePositions(listOf(0, 1, 3, 4), 4))
        assertFalse(hasCompleteNormalizedMessagePositions(listOf(0, 1, 1, 2), 3))
        assertFalse(hasCompleteNormalizedMessagePositions(listOf(-1, 0, 1), 3))
    }

    @Test
    fun rejectsInternalGapsEvenWhenLegacyPayloadWasAlreadyCompacted() {
        assertTrue(hasCompleteNormalizedMessagePositions(listOf(0, 1, 2)))
        assertFalse(hasCompleteNormalizedMessagePositions(listOf(0, 1, 3)))
        assertFalse(hasCompleteNormalizedMessagePositions(listOf(1, 2, 3)))
    }
}
