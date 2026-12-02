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
            pcapFileMiB = 30,
            pcapFileCount = 4,
            eventFileMiB = 1,
            eventFileCount = 8
        )

        assertEquals(TrafficCaptureLimits.MAX_TOTAL_MIB, limits.totalMiB)
        assertEquals(1024 * 1024, limits.eventFileBytes)
    }

    @Test
    fun parsesRootPackageUidInventoryAndGroupsSharedUids() {
        val parsed = parseTrafficPackageUidInventory(
            """
            package:com.example.alpha uid:10123
            package:com.example.beta uid:10123
            package:com.example.other uid:10124
            invalid line
            """.trimIndent()
        )

        assertEquals(
            mapOf(
                10123 to listOf("com.example.alpha", "com.example.beta"),
                10124 to listOf("com.example.other")
            ),
            parsed
        )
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
                eventFileMiB = 1,
                eventFileCount = 2
            )
        }
    }
}
