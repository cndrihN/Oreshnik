package com.cndrih.oreshnik

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Verifies the process-scoped task coordinator keeps two conversations' live tasks isolated
 * while they run concurrently, and that cancelling one leaves the other untouched.
 */
@RunWith(AndroidJUnit4::class)
class ConcurrentChatTaskIsolationTest {
    @Test
    fun concurrentSessionsKeepIndependentStateAndCancelIndependently() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<OreshnikApplication>()
        val suffix = UUID.randomUUID().toString()
        val sessionA = "concurrent-A-$suffix"
        val sessionB = "concurrent-B-$suffix"
        val runA = "run-A-$suffix"
        val runB = "run-B-$suffix"

        val execA = app.createAgentExecution(sessionA, false, 9_001L)
        val execB = app.createAgentExecution(sessionB, false, 9_002L)
        val startedA = CompletableDeferred<Unit>()
        val startedB = CompletableDeferred<Unit>()
        var jobA: kotlinx.coroutines.Job? = null
        var jobB: kotlinx.coroutines.Job? = null
        try {
            app.bindAgentRunId(execA, runA)
            app.bindAgentRunId(execB, runB)
            assertSame(execA, app.findAgentExecutionByRunId(runA))
            assertSame(execB, app.findAgentExecutionByRunId(runB))
            assertEquals(sessionA, app.findAgentExecutionByRunId(runA)?.sessionId)
            assertEquals(sessionB, app.findAgentExecutionByRunId(runB)?.sessionId)

            jobA = app.agentTaskScope.launch(AgentTaskContextElement(execA)) {
                assertSame(execA, AgentTaskExecutionContext.current())
                execA.liveSteps.add("note|A started")
                execA.streamBuffer.append("answer A")
                startedA.complete(Unit)
                delay(60_000L)
            }
            jobB = app.agentTaskScope.launch(AgentTaskContextElement(execB)) {
                assertSame(execB, AgentTaskExecutionContext.current())
                execB.liveSteps.add("note|B started")
                execB.streamBuffer.append("answer B")
                startedB.complete(Unit)
                delay(60_000L)
            }
            execA.job = jobA
            execB.job = jobB
            withTimeout(10_000L) {
                startedA.await()
                startedB.await()
            }

            assertTrue(jobA.isActive)
            assertTrue(jobB.isActive)
            assertTrue(app.hasActiveAgentTasks())
            assertEquals(listOf("note|A started"), execA.liveSteps.toList())
            assertEquals(listOf("note|B started"), execB.liveSteps.toList())
            assertEquals("answer A", execA.streamBuffer.toString())
            assertEquals("answer B", execB.streamBuffer.toString())

            // Cancelling B must not retarget or stop A.
            assertTrue(app.cancelAgentTask(runB, "Cancelled session B"))
            withTimeout(10_000L) { jobB.join() }
            assertFalse(jobB.isActive)
            assertTrue(jobA.isActive)
            assertTrue(app.hasActiveAgentTasks())
            assertEquals("answer A", execA.streamBuffer.toString())
            assertEquals("answer B", execB.streamBuffer.toString())

            // Removing B frees its conversation slot and run-id index while A keeps running.
            app.removeAgentExecution(execB)
            assertTrue(app.hasActiveAgentTasks())
            assertSame(execA, app.findAgentExecutionByRunId(runA))
            assertTrue(app.findAgentExecutionByRunId(runB) == null)
            val replacementB = app.createAgentExecution(sessionB, false, 9_003L)
            assertTrue(replacementB.key != execA.key)
            app.removeAgentExecution(replacementB)
        } finally {
            jobA?.cancel()
            jobB?.cancel()
            app.removeAgentExecution(execA)
            app.removeAgentExecution(execB)
        }
    }
}
