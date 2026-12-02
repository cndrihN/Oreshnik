package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationHistoryNormalizationTest {
    @Test
    fun collapsesOnlyAdjacentIdenticalAssistantReplies() {
        val original = listOf(
            ChatMessage("user", "Hi", 1L),
            ChatMessage("assistant", "Hello there", 2L),
            ChatMessage("assistant", "Hello there", 3L),
            ChatMessage("user", "Thanks", 4L),
            ChatMessage("assistant", "You're welcome", 5L)
        )

        val normalized = normalizeConversationHistory(original)

        assertEquals(listOf(1L, 2L, 4L, 5L), normalized.map { it.createdAt })
    }

    @Test
    fun preservesRepeatedUserPromptsAndDifferentAssistantReplies() {
        val original = listOf(
            ChatMessage("user", "Hi", 1L),
            ChatMessage("user", "Hi", 2L),
            ChatMessage("assistant", "Hello", 3L),
            ChatMessage("assistant", "Hello again", 4L)
        )

        assertEquals(original, normalizeConversationHistory(original))
    }

    @Test
    fun doesNotCollapseTransientErrorNotices() {
        val notice = ChatMessage("assistant", ChatMessage.REQUEST_ERROR_PREFIX + "offline", 2L)
        val original = listOf(notice, notice.copy(createdAt = 3L))

        assertEquals(original, normalizeConversationHistory(original))
    }

    @Test
    fun doesNotCollapseNonAdjacentRepeatedAssistantReplies() {
        val original = listOf(
            ChatMessage("assistant", "Hello", 1L),
            ChatMessage("user", "Again", 2L),
            ChatMessage("assistant", "Hello", 3L)
        )

        assertEquals(original, normalizeConversationHistory(original))
    }
}
