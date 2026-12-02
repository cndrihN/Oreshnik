package com.cndrih.oreshnik.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TrafficCaptureLimitsTest {
    @Test
    fun defaultCaptureLimitsRemainBounded() {
        val limits = TrafficCaptureLimits.DEFAULT

        assertEquals(4, limits.pcapFileMiB)
        assertEquals(2, limits.pcapFileCount)
        assertEquals(1, limits.eventFileMiB)
        assertEquals(2, limits.eventFileCount)
        assertEquals(8, limits.pcapMaxMiB)
        assertEquals(2, limits.eventMaxMiB)
        assertEquals(10, limits.totalMiB)
    }

    @Test
    fun allowsMaximumConfiguredRingWithinCombinedCap() {
        val limits = TrafficCaptureLimits(
            pcapFileMiB = 32,
            pcapFileCount = 4,
            eventFileMiB = 4,
            eventFileCount = 8
        )

        assertEquals(TrafficCaptureLimits.MAX_TOTAL_MIB, limits.totalMiB)
        assertEquals(4 * 1024 * 1024, limits.eventFileBytes)
    }

    @Test
    fun rejectsOutOfRangeFileSizeAndCounts() {
        assertThrows(IllegalArgumentException::class.java) {
            TrafficCaptureLimits(pcapFileMiB = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TrafficCaptureLimits(pcapFileCount = 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TrafficCaptureLimits(eventFileMiB = 5)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TrafficCaptureLimits(eventFileCount = 9)
        }
    }

    @Test
    fun rejectsCombinedRetentionAboveHardCap() {
        assertThrows(IllegalArgumentException::class.java) {
            TrafficCaptureLimits(
                pcapFileMiB = 32,
                pcapFileCount = 4,
                eventFileMiB = 4,
                eventFileCount = 9
            )
        }
    }
}
