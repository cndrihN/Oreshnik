package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourcePressurePolicyTest {
    @Test
    fun systemLowMemoryForcesSingleWorker() {
        assertEquals(
            1,
            ResourcePressurePolicy.recommendedWorkers(
                cpuCount = 8,
                availableMemoryBytes = 3L * 1024L * 1024L * 1024L,
                memoryThresholdBytes = 512L * 1024L * 1024L,
                systemLowMemory = true,
                appHeapPressure = false
            )
        )
    }

    @Test
    fun appHeapPressureForcesSingleWorker() {
        assertEquals(
            1,
            ResourcePressurePolicy.recommendedWorkers(
                cpuCount = 8,
                availableMemoryBytes = 4L * 1024L * 1024L * 1024L,
                memoryThresholdBytes = 512L * 1024L * 1024L,
                systemLowMemory = false,
                appHeapPressure = true
            )
        )
    }

    @Test
    fun healthyDeviceUsesMemoryAndCpuBoundedWorkerCount() {
        val workers = ResourcePressurePolicy.recommendedWorkers(
            cpuCount = 8,
            availableMemoryBytes = 4L * 1024L * 1024L * 1024L,
            memoryThresholdBytes = 512L * 1024L * 1024L,
            systemLowMemory = false,
            appHeapPressure = false
        )
        assertEquals(4, workers)
        assertFalse(
            ResourcePressurePolicy.isConstrained(
                availableMemoryBytes = 4L * 1024L * 1024L * 1024L,
                memoryThresholdBytes = 512L * 1024L * 1024L,
                systemLowMemory = false,
                appHeapPressure = false
            )
        )
    }

    @Test
    fun constrainedAvailableMemoryIsDetectedBeforeLowMemoryCallback() {
        assertTrue(
            ResourcePressurePolicy.isConstrained(
                availableMemoryBytes = 700L * 1024L * 1024L,
                memoryThresholdBytes = 512L * 1024L * 1024L,
                systemLowMemory = false,
                appHeapPressure = false
            )
        )
    }

    @Test
    fun lowCpuCountIsRespected() {
        assertEquals(
            2,
            ResourcePressurePolicy.recommendedWorkers(
                cpuCount = 2,
                availableMemoryBytes = 4L * 1024L * 1024L * 1024L,
                memoryThresholdBytes = 512L * 1024L * 1024L,
                systemLowMemory = false,
                appHeapPressure = false
            )
        )
    }
}
