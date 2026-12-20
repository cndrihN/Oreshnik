package com.cndrih.oreshnik

import com.cndrih.oreshnik.data.ChatSubmissionGate
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskRegistryTest {
    private fun execution(
        sessionId: String?,
        placeholder: Long,
        incognito: Boolean = false
    ) = AgentTaskExecutionState(sessionId, incognito, placeholder)

    @Test
    fun independentConversationsRunConcurrentlyWithUniqueOwnership() {
        val registry = AgentTaskRegistry(maxConcurrent = 3)
        val first = execution("conversation-A", 101L).apply { job = Job() }
        val second = execution("conversation-B", 202L).apply { job = Job() }

        val firstResult = registry.tryRegister(first)
        val secondResult = registry.tryRegister(second)
        assertTrue(firstResult is AgentTaskRegistration.Started)
        assertTrue(secondResult is AgentTaskRegistration.Started)
        assertEquals(2, registry.registeredCount())
        assertEquals(2, registry.activeCount())
        assertTrue(registry.hasActive())
        assertEquals(setOf(101L, 202L), registry.activePlaceholders())

        registry.bindRunId(first, "run-a")
        registry.bindRunId(second, "run-b")
        assertSame(first, registry.findByRunId("run-a"))
        assertSame(second, registry.findByRunId("run-b"))
        assertEquals("conversation-A", registry.findByRunId("run-a")?.sessionId)
        assertEquals("conversation-B", registry.findByRunId("run-b")?.sessionId)
        assertSame(first, registry.find(first.key))
        assertSame(second, registry.find(second.key))

        assertTrue(registry.remove(first))
        assertNull(registry.find(first.key))
        assertNull(registry.findByRunId("run-a"))
        assertTrue(registry.hasActive())
        assertEquals(1, registry.registeredCount())
        assertTrue(registry.remove(second))
        assertFalse(registry.hasActive())
    }

    @Test
    fun sameConversationRejectsASecondTask() {
        val registry = AgentTaskRegistry(maxConcurrent = 3)
        val first = execution("conversation-A", 101L).apply { job = Job() }
        val duplicate = execution("conversation-A", 102L).apply { job = Job() }

        assertTrue(registry.tryRegister(first) is AgentTaskRegistration.Started)
        val result = registry.tryRegister(duplicate)
        assertTrue(result is AgentTaskRegistration.ConversationBusy)
        assertSame(first, (result as AgentTaskRegistration.ConversationBusy).execution)
        assertEquals(1, registry.registeredCount())
        assertSame(first, registry.find("session:conversation-A"))
    }

    @Test
    fun boundedConcurrencyRejectsTasksBeyondTheLimit() {
        val registry = AgentTaskRegistry(maxConcurrent = 2)
        val first = execution("conversation-A", 1L).apply { job = Job() }
        val second = execution("conversation-B", 2L).apply { job = Job() }
        val third = execution("conversation-C", 3L).apply { job = Job() }

        assertTrue(registry.tryRegister(first) is AgentTaskRegistration.Started)
        assertTrue(registry.tryRegister(second) is AgentTaskRegistration.Started)
        val rejected = registry.tryRegister(third)
        assertTrue(rejected is AgentTaskRegistration.CapacityReached)
        val capacity = rejected as AgentTaskRegistration.CapacityReached
        assertEquals(2, capacity.activeTasks)
        assertEquals(2, capacity.maxConcurrent)
        assertNull(registry.find(third.key))

        // Finishing one task frees a slot for another conversation.
        assertTrue(registry.remove(first))
        assertTrue(registry.tryRegister(third) is AgentTaskRegistration.Started)
        assertEquals(2, registry.registeredCount())
    }

    @Test
    fun incognitoTaskUsesItsOwnConversationSlot() {
        val registry = AgentTaskRegistry(maxConcurrent = 2)
        val regular = execution("conversation-A", 1L).apply { job = Job() }
        val incognito = execution(null, 2L, incognito = true).apply { job = Job() }

        assertTrue(registry.tryRegister(regular) is AgentTaskRegistration.Started)
        assertTrue(registry.tryRegister(incognito) is AgentTaskRegistration.Started)
        assertSame(incognito, registry.find(AgentTaskExecutionState.INCOGNITO_KEY))
        assertSame(regular, registry.find("session:conversation-A"))
    }

    @Test
    fun cancellingOneTaskLeavesOtherConversationsRunning() {
        val registry = AgentTaskRegistry(maxConcurrent = 3)
        val first = execution("conversation-A", 11L).apply { job = Job() }
        val second = execution("conversation-B", 22L).apply { job = Job() }
        registry.tryRegister(first)
        registry.tryRegister(second)
        registry.bindRunId(first, "run-a")
        registry.bindRunId(second, "run-b")

        assertTrue(registry.cancel("run-b", "Cancelled from chat B"))
        assertTrue(first.job?.isActive == true)
        assertFalse(second.job?.isActive == true)
        assertTrue(registry.hasActive())
        assertEquals(setOf(11L), registry.activePlaceholders())
        assertFalse(registry.cancel("run-unknown", "missing"))
        assertTrue(first.job?.isActive == true)
    }

    @Test
    fun rebindingRunIdReplacesThePreviousIndexEntry() {
        val registry = AgentTaskRegistry(maxConcurrent = 2)
        val task = execution("conversation-A", 1L).apply { job = Job() }
        registry.tryRegister(task)

        registry.bindRunId(task, "run-old")
        assertSame(task, registry.findByRunId("run-old"))
        registry.bindRunId(task, "run-new")
        assertNull(registry.findByRunId("run-old"))
        assertSame(task, registry.findByRunId("run-new"))
        registry.bindRunId(task, null)
        assertNull(registry.findByRunId("run-new"))
    }

    @Test
    fun staleRemovalCannotDropANewerTaskInTheSameConversation() {
        val registry = AgentTaskRegistry(maxConcurrent = 2)
        val oldTask = execution("conversation-A", 1L).apply { job = Job() }
        registry.tryRegister(oldTask)
        assertTrue(registry.remove(oldTask))

        val replacement = execution("conversation-A", 2L).apply { job = Job() }
        assertTrue(registry.tryRegister(replacement) is AgentTaskRegistration.Started)
        assertFalse(registry.remove(oldTask))
        assertSame(replacement, registry.find("session:conversation-A"))
    }

    @Test
    fun submissionGateDebouncesWithinEachConversationOnly() {
        val gate = ChatSubmissionGate(duplicateWindowMs = 850L)

        assertTrue(gate.accept("same text", 1_000L, "session:A"))
        assertFalse(gate.accept("same text", 1_100L, "session:A"))
        // The identical submission in another session is a distinct event.
        assertTrue(gate.accept("same text", 1_100L, "session:B"))
        assertFalse(gate.accept("same text", 1_200L, "session:B"))
        // After the debounce window the same session may submit again.
        assertTrue(gate.accept("same text", 2_000L, "session:A"))
        // Default (unscoped) behavior remains compatible.
        assertTrue(gate.accept("same text", 3_000L))
        assertFalse(gate.accept("same text", 3_100L))
    }
}
