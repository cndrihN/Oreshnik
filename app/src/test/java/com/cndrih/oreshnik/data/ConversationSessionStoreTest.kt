package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    @Test
    fun metadataOnlyLegacySnapshotCannotReplaceExistingRoomMessages() {
        assertFalse(
            shouldRestoreLegacySessionPayload(
                existingNormalizedMessageCount = 4,
                existingPayloadMessageCount = 0,
                incomingPayloadMessageCount = 0
            )
        )
    }

    @Test
    fun fullLegacyPayloadCanRestoreOnlyWhenRoomHasNoMessagesAnywhere() {
        assertTrue(
            shouldRestoreLegacySessionPayload(
                existingNormalizedMessageCount = 0,
                existingPayloadMessageCount = 0,
                incomingPayloadMessageCount = 3
            )
        )
        assertFalse(
            shouldRestoreLegacySessionPayload(
                existingNormalizedMessageCount = 0,
                existingPayloadMessageCount = 2,
                incomingPayloadMessageCount = 3
            )
        )
        assertFalse(
            shouldRestoreLegacySessionPayload(
                existingNormalizedMessageCount = 1,
                existingPayloadMessageCount = 2,
                incomingPayloadMessageCount = 0
            )
        )
    }


    @Test
    fun staleBlankAssistantSnapshotDoesNotErasePersistedCompletedReply() {
        val savedReply = ChatMessage("assistant", "Completed Vercel MCP check", 20L)
        val stalePlaceholder = ChatMessage("assistant", "", 20L)

        assertEquals(
            listOf(savedReply),
            mergeConversationMessages(
                current = listOf(savedReply),
                incoming = listOf(stalePlaceholder)
            )
        )
    }

    @Test
    fun newBlankAssistantPlaceholderIsStillAddedWhenNoCompletedReplyExists() {
        val user = ChatMessage("user", "Check the MCP connection", 19L)
        val placeholder = ChatMessage("assistant", "", 20L)

        assertEquals(
            listOf(user, placeholder),
            mergeConversationMessages(
                current = listOf(user),
                incoming = listOf(user, placeholder)
            )
        )
    }

}
