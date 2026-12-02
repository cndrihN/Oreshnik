package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskFollowUpGateTest {
    @Test
    fun drainsQueuedFollowUpsExactlyOnce() {
        val gate = AgentTaskFollowUpGate()
        val first = ChatMessage("user", "Add a settings page", 1L)
        val second = ChatMessage("user", "Keep the dark theme", 2L)

        gate.begin()
        assertTrue(gate.offer(first))
        assertTrue(gate.offer(second))
        assertEquals(listOf(first, second), gate.drain())
        assertEquals(emptyList<ChatMessage>(), gate.drain())
        assertTrue(gate.isAccepting())
    }

    @Test
    fun closeWhenEmptyAtomicallyRejectsLateFollowUps() {
        val gate = AgentTaskFollowUpGate()
        gate.begin()

        assertEquals(emptyList<ChatMessage>(), gate.drain(closeWhenEmpty = true))
        assertFalse(gate.isAccepting())
        assertFalse(gate.offer(ChatMessage("user", "Too late", 3L)))
        assertEquals(emptyList<ChatMessage>(), gate.drain())
    }

    @Test
    fun queuedFollowUpKeepsGateOpenForNextModelRound() {
        val gate = AgentTaskFollowUpGate()
        val followUp = ChatMessage("user", "Also add tests", 4L)
        gate.begin()
        assertTrue(gate.offer(followUp))

        assertEquals(listOf(followUp), gate.drain(closeWhenEmpty = true))
        assertTrue(gate.isAccepting())

        assertEquals(emptyList<ChatMessage>(), gate.drain(closeWhenEmpty = true))
        assertFalse(gate.isAccepting())
    }

    @Test
    fun closeAndDrainPreservesAcceptedMessagesButRejectsNewOnes() {
        val gate = AgentTaskFollowUpGate()
        val followUp = ChatMessage("user", "Finish the README", 5L)
        gate.begin()
        assertTrue(gate.offer(followUp))

        assertEquals(listOf(followUp), gate.closeAndDrain())
        assertEquals(emptyList<ChatMessage>(), gate.closeAndDrain())
        assertFalse(gate.offer(ChatMessage("user", "Another request", 6L)))
    }

    @Test
    fun rejectsDuplicateComposerEventsButAllowsDifferentFollowUpText() {
        val gate = ChatSubmissionGate(850L)

        assertTrue(gate.accept("Hi", 1000L))
        assertFalse(gate.accept("Hi", 1001L))
        assertTrue(gate.accept("Hello", 1002L))
        assertTrue(gate.accept("Hi", 1900L))
    }

    @Test
    fun doesNotDebounceTheSameTextAfterTheDuplicateWindow() {
        val gate = ChatSubmissionGate(850L)

        assertTrue(gate.accept("Run the build", 1000L))
        assertTrue(gate.accept("Run the build", 1851L))
    }
}
