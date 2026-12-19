package com.cndrih.oreshnik

import com.cndrih.oreshnik.data.ChatMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AgentTaskExecutionStateTest {
    @Test
    fun concurrentConversationsKeepStreamingAndTimelineStateSeparate() = runBlocking {
        val first = AgentTaskExecutionState("conversation-A", false, 101L)
        val second = AgentTaskExecutionState("conversation-B", false, 202L)
        assertNotEquals(first.key, second.key)

        val firstRun = async(Dispatchers.Default + AgentTaskContextElement(first)) {
            assertSame(first, AgentTaskExecutionContext.current())
            first.followUpGate.begin()
            first.followUpGate.offer(ChatMessage("user", "follow-up A", 102L))
            first.liveSteps.add("model|A is thinking")
            first.streamBuffer.append("answer A")
            delay(80L)
            assertSame(first, AgentTaskExecutionContext.current())
            first.liveSteps.add("note|A completed")
        }
        val secondRun = async(Dispatchers.Default + AgentTaskContextElement(second)) {
            assertSame(second, AgentTaskExecutionContext.current())
            second.followUpGate.begin()
            second.followUpGate.offer(ChatMessage("user", "follow-up B", 203L))
            second.liveSteps.add("model|B is thinking")
            second.streamBuffer.append("answer B")
            delay(40L)
            assertSame(second, AgentTaskExecutionContext.current())
            second.liveSteps.add("note|B completed")
        }
        firstRun.await()
        secondRun.await()

        assertEquals("answer A", first.streamBuffer.toString())
        assertEquals("answer B", second.streamBuffer.toString())
        assertEquals(listOf("model|A is thinking", "note|A completed"), first.liveSteps.toList())
        assertEquals(listOf("model|B is thinking", "note|B completed"), second.liveSteps.toList())
        assertEquals("follow-up A", first.followUpGate.drain().single().content)
        assertEquals("follow-up B", second.followUpGate.drain().single().content)
    }

    @Test
    fun incognitoStateHasItsOwnExecutionKey() {
        val regular = AgentTaskExecutionState("conversation-A", false, 1L)
        val incognito = AgentTaskExecutionState(null, true, 2L)
        assertNotEquals(regular.key, incognito.key)
    }
}
