package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwarmExecutionReducerTest {

    private fun initialize(runId: String = "run-1"): SwarmExecutionSnapshot =
        SwarmExecutionReducer.reduce(
            current = null,
            conversationId = "conversation-1",
            placeholderTimestamp = 1234L,
            event = SwarmLifecycleEvent(
                runId = runId,
                type = SwarmLifecycleEventType.INITIALIZING,
                atEpochMillis = 1_000L,
                agents = listOf(
                    SwarmAgentDescriptor("research-1", "Research", "Research"),
                    SwarmAgentDescriptor("analysis-1", "Analysis", "Analysis"),
                    SwarmAgentDescriptor("coding-1", "Coding", "Coding")
                ),
                maxParallelism = 2
            ),
            eventElapsedRealtime = 10_000L,
            bootTimeEpoch = 900_000L
        )!!

    private fun event(
        runId: String,
        type: SwarmLifecycleEventType,
        at: Long,
        agentId: String = ""
    ) = SwarmLifecycleEvent(runId, type, at, agentId)

    private fun reduce(
        current: SwarmExecutionSnapshot,
        type: SwarmLifecycleEventType,
        at: Long,
        elapsed: Long,
        agentId: String = ""
    ) = SwarmExecutionReducer.reduce(
        current = current,
        conversationId = current.conversationId,
        placeholderTimestamp = current.placeholderTimestamp,
        event = event(current.runId, type, at, agentId),
        eventElapsedRealtime = elapsed,
        bootTimeEpoch = 900_000L
    )!!

    @Test
    fun initializationDoesNotClaimThatAnyAgentHasStarted() {
        val snapshot = initialize()

        assertEquals(SwarmOrchestrationStatus.INITIALIZING, snapshot.status)
        assertNull(snapshot.orchestrationStartedAt)
        assertNull(snapshot.orchestrationStartedElapsedRealtime)
        assertEquals(3, snapshot.recruitedAgentCount)
        assertEquals(0, snapshot.activeAgentCount)
        assertEquals(3, snapshot.waitingAgentCount)
        assertEquals(0, snapshot.activeSwarmCount)
        assertEquals(0, snapshot.overallProgress)
        assertTrue(snapshot.swarms.all { it.status == SwarmGroupStatus.WAITING })
        assertTrue(snapshot.liveActivityEvents.all { it.kind == "recruited" })
    }

    @Test
    fun firstChildStartSetsOrchestrationStartAndEachSwarmTracksItsOwnStart() {
        var snapshot = initialize()
        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_STARTED, 2_000L, 11_000L, "research-1")

        assertEquals(SwarmOrchestrationStatus.RUNNING, snapshot.status)
        assertEquals(2_000L, snapshot.orchestrationStartedAt)
        assertEquals(11_000L, snapshot.orchestrationStartedElapsedRealtime)
        assertEquals(1, snapshot.activeAgentCount)
        assertEquals(2, snapshot.waitingAgentCount)
        assertEquals(1, snapshot.activeSwarmCount)

        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_STARTED, 3_500L, 12_500L, "coding-1")
        val research = snapshot.swarms.first { it.name == "Research" }
        val coding = snapshot.swarms.first { it.name == "Coding" }
        val analysis = snapshot.swarms.first { it.name == "Analysis" }

        assertEquals(2_000L, research.startedAt)
        assertEquals(3_500L, coding.startedAt)
        assertNull(analysis.startedAt)
        assertEquals(SwarmGroupStatus.WAITING, analysis.status)
        assertEquals(2, snapshot.activeSwarmCount)
        assertEquals(2, snapshot.activeAgentCount)
    }

    @Test
    fun progressAndCompletionUseActualSettledAgentStates() {
        var snapshot = initialize()
        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_STARTED, 2_000L, 11_000L, "research-1")
        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_STARTED, 3_000L, 12_000L, "analysis-1")
        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_COMPLETED, 4_000L, 13_000L, "research-1")

        assertEquals(33, snapshot.overallProgress)
        assertEquals(1, snapshot.completedAgentCount)
        assertEquals(1, snapshot.activeAgentCount)
        assertEquals(1, snapshot.waitingAgentCount)
        assertEquals(SwarmGroupStatus.COMPLETED, snapshot.swarms.first { it.name == "Research" }.status)
        assertEquals(0, snapshot.swarms.first { it.name == "Coding" }.let(snapshot::swarmProgress))

        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_FAILED, 5_000L, 14_000L, "analysis-1")
        assertEquals(66, snapshot.overallProgress)
        assertEquals(1, snapshot.failedAgentCount)
        assertEquals(SwarmOrchestrationStatus.RUNNING, snapshot.status)

        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_STARTED, 5_500L, 14_500L, "coding-1")
        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_COMPLETED, 6_000L, 15_000L, "coding-1")
        assertEquals(100, snapshot.overallProgress)
        assertEquals(SwarmOrchestrationStatus.RUNNING, snapshot.status)
        assertNull(snapshot.orchestrationCompletedAt)
        assertEquals(0, snapshot.activeAgentCount)
        assertEquals(0, snapshot.waitingAgentCount)
        assertEquals(0L, snapshot.estimatedRemainingMillis())

        snapshot = reduce(snapshot, SwarmLifecycleEventType.ORCHESTRATION_COMPLETED, 6_500L, 15_500L)
        assertEquals(SwarmOrchestrationStatus.COMPLETED, snapshot.status)
        assertEquals(6_500L, snapshot.orchestrationCompletedAt)
        assertEquals(4_500L, snapshot.elapsedDurationMillis(16_000L, 7_000L, 900_000L))
        assertTrue(snapshot.liveActivityEvents.any { it.kind == "swarm_started" })
        assertTrue(snapshot.liveActivityEvents.any { it.kind == "swarm_completed" })
        assertTrue(snapshot.liveActivityEvents.any { it.kind == "agent_failed" })
        assertTrue(snapshot.liveActivityEvents.any { it.kind == "orchestration_completed" })
    }

    @Test
    fun eventsFromAnotherRunCannotOverwriteThisRun() {
        val snapshot = initialize("run-1")
        val result = SwarmExecutionReducer.reduce(
            current = snapshot,
            conversationId = snapshot.conversationId,
            placeholderTimestamp = snapshot.placeholderTimestamp,
            event = SwarmLifecycleEvent(
                runId = "run-2",
                type = SwarmLifecycleEventType.AGENT_STARTED,
                atEpochMillis = 2_000L,
                agentId = "research-1"
            ),
            eventElapsedRealtime = 11_000L,
            bootTimeEpoch = 900_000L
        )

        assertNotNull(result)
        assertEquals(snapshot, result)
        assertNull(result?.orchestrationStartedAt)
        assertEquals("run-1", result?.runId)
    }
    @Test
    fun recordsActualToolUseEventsForTheAgentThatRequestedThem() {
        var snapshot = initialize()
        snapshot = reduce(snapshot, SwarmLifecycleEventType.AGENT_STARTED, 2_000L, 11_000L, "research-1")

        fun recordTool(type: SwarmLifecycleEventType, at: Long) {
            snapshot = SwarmExecutionReducer.reduce(
                current = snapshot,
                conversationId = snapshot.conversationId,
                placeholderTimestamp = snapshot.placeholderTimestamp,
                event = SwarmLifecycleEvent(
                    runId = snapshot.runId,
                    type = type,
                    atEpochMillis = at,
                    agentId = "research-1",
                    toolName = "workspace_command_run"
                ),
                eventElapsedRealtime = 11_000L + (at - 2_000L),
                bootTimeEpoch = 900_000L
            )!!
        }

        recordTool(SwarmLifecycleEventType.AGENT_TOOL_STARTED, 2_500L)
        recordTool(SwarmLifecycleEventType.AGENT_TOOL_COMPLETED, 3_200L)

        assertEquals(1, snapshot.activeAgentCount)
        assertEquals(2_000L, snapshot.orchestrationStartedAt)
        assertTrue(snapshot.liveActivityEvents.any {
            it.kind == "agent_tool_started" && it.message.contains("workspace_command_run")
        })
        assertTrue(snapshot.liveActivityEvents.any {
            it.kind == "agent_tool_completed" && it.message.contains("Research Swarm")
        })
    }

    @Test
    fun aSecondInvocationInTheSameTaskReplacesThePreviousSnapshot() {
        val first = initialize("swarm-invocation-1")
        val terminal = SwarmExecutionReducer.reduce(
            current = first,
            conversationId = first.conversationId,
            placeholderTimestamp = first.placeholderTimestamp,
            event = SwarmLifecycleEvent(
                runId = first.runId,
                type = SwarmLifecycleEventType.ORCHESTRATION_COMPLETED,
                atEpochMillis = 2_000L,
                detail = "First swarm completed."
            ),
            eventElapsedRealtime = 11_000L,
            bootTimeEpoch = 900_000L
        )!!
        val second = SwarmExecutionReducer.reduce(
            current = terminal,
            conversationId = terminal.conversationId,
            placeholderTimestamp = terminal.placeholderTimestamp,
            event = SwarmLifecycleEvent(
                runId = "swarm-invocation-2",
                type = SwarmLifecycleEventType.INITIALIZING,
                atEpochMillis = 3_000L,
                agents = listOf(SwarmAgentDescriptor("new-worker", "Developer", "Implementation")),
                maxParallelism = 1,
                taskRunId = "parent-task-run"
            ),
            eventElapsedRealtime = 12_000L,
            bootTimeEpoch = 900_000L
        )!!

        assertEquals("swarm-invocation-2", second.runId)
        assertEquals(SwarmOrchestrationStatus.INITIALIZING, second.status)
        assertEquals(listOf("new-worker"), second.agents.map { it.id })
        assertEquals(1, second.waitingAgentCount)
        assertNull(second.orchestrationStartedAt)
    }

    @Test
    fun groupIdsRemainDistinctForPunctuationAndUnicodeNames() {
        val descriptors = listOf(
            SwarmAgentDescriptor("cpp", "Engineer", "C++"),
            SwarmAgentDescriptor("csharp", "Engineer", "C#"),
            SwarmAgentDescriptor("chinese", "Researcher", "研究"),
            SwarmAgentDescriptor("arabic", "Researcher", "بحث")
        )
        val snapshot = SwarmExecutionReducer.reduce(
            current = null,
            conversationId = "conversation-1",
            placeholderTimestamp = 1234L,
            event = SwarmLifecycleEvent(
                runId = "run-groups",
                type = SwarmLifecycleEventType.INITIALIZING,
                atEpochMillis = 1_000L,
                agents = descriptors,
                maxParallelism = 2
            ),
            eventElapsedRealtime = 10_000L,
            bootTimeEpoch = 900_000L
        )!!

        assertEquals(4, snapshot.swarms.size)
        assertEquals(4, snapshot.swarms.map { it.id }.distinct().size)
    }

    @Test
    fun interruptedSwarmCanBeFailedUsingInvocationIdWhileRetainingParentTaskId() {
        val initial = initialize("swarm-invocation-7")
        val recovered = SwarmExecutionReducer.reduce(
            current = initial,
            conversationId = initial.conversationId,
            placeholderTimestamp = initial.placeholderTimestamp,
            event = SwarmLifecycleEvent(
                runId = "swarm-invocation-7",
                type = SwarmLifecycleEventType.ORCHESTRATION_FAILED,
                atEpochMillis = 8_000L,
                detail = "Execution was interrupted when Oreshnik closed.",
                taskRunId = "parent-task-run-7"
            ),
            eventElapsedRealtime = 17_000L,
            bootTimeEpoch = 900_000L
        )!!

        assertEquals(SwarmOrchestrationStatus.FAILED, recovered.status)
        assertEquals("swarm-invocation-7", recovered.runId)
        assertEquals(3, recovered.failedAgentCount)
        assertEquals(0, recovered.activeAgentCount)
        assertTrue(recovered.liveActivityEvents.any {
            it.kind == "orchestration_failed" &&
                it.message.contains("Execution was interrupted when Oreshnik closed.")
        })
    }

}
