package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationSessionStoreTest {
    @Test
    fun mergePreservesNewerConcurrentTurnsMissingFromOlderSnapshot() {
        val initial = ChatMessage("user", "first", 10L)
        val backgroundReply = ChatMessage("assistant", "working", 20L)
        val concurrentUser = ChatMessage("user", "follow-up", 30L)
        val merged = mergeConversationMessages(
            current = listOf(initial, backgroundReply, concurrentUser),
            incoming = listOf(initial, backgroundReply.copy(content = "finished"))
        )
        assertEquals(listOf(initial, backgroundReply.copy(content = "finished"), concurrentUser), merged)
    }

    @Test
    fun incomingSnapshotUpdatesTheSameStreamingPlaceholder() {
        val placeholder = ChatMessage("assistant", "partial", 50L)
        val completed = placeholder.copy(content = "completed reply")
        assertEquals(listOf(completed), mergeConversationMessages(listOf(placeholder), listOf(completed)))
    }

    @Test
    fun identicalAssistantRepliesAtDifferentTimesAreNotCollapsed() {
        val first = ChatMessage("assistant", "Done", 50L)
        val second = ChatMessage("assistant", "Done", 51L)
        assertEquals(listOf(first, second), normalizeConversationHistory(listOf(first, second)))
    }

    @Test
    fun sameMillisecondMessagesWithSameRoleRemainDistinct() {
        val first = ChatMessage("assistant", "first", 50L)
        val second = ChatMessage("assistant", "second", 50L)
        val updatedFirst = first.copy(content = "first updated")

        assertEquals(
            listOf(updatedFirst, second),
            mergeConversationMessages(
                listOf(first, second),
                listOf(updatedFirst, second)
            )
        )
    }
}
