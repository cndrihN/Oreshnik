package com.cndrih.oreshnik.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestRequestGateTest {
    @Test
    fun newerNavigationSupersedesAnOlderPendingLoad() {
        val gate = LatestRequestGate()
        val oldRequest = gate.begin()
        val newRequest = gate.begin()

        assertFalse(gate.isCurrent(oldRequest))
        assertTrue(gate.isCurrent(newRequest))
    }

    @Test
    fun currentRequestStaysValidUntilAnotherRequestStarts() {
        val gate = LatestRequestGate()
        val request = gate.begin()

        assertTrue(gate.isCurrent(request))
        assertTrue(gate.isCurrent(request))
        gate.begin()
        assertFalse(gate.isCurrent(request))
    }
}
