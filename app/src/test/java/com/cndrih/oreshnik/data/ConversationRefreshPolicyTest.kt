package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationRefreshPolicyTest {
    @Test
    fun doesNotReplaceIncognitoTimelineWithSavedConversation() {
        assertFalse(ConversationRefreshPolicy.shouldReloadFromRoom(isIncognito = true))
    }

    @Test
    fun allowsSavedConversationRefreshOutsideIncognito() {
        assertTrue(ConversationRefreshPolicy.shouldReloadFromRoom(isIncognito = false))
    }

    @Test
    fun redrawsTheVisibleIncognitoChatWhenItsTaskFinishes() {
        assertTrue(
            ConversationRefreshPolicy.shouldRefreshVisibleChat(
                taskWasIncognito = true,
                visibleIsIncognito = true,
                taskSessionId = null,
                visibleSessionId = null
            )
        )
    }

    @Test
    fun redrawsOnlyTheSavedConversationThatOwnsTheTask() {
        assertTrue(
            ConversationRefreshPolicy.shouldRefreshVisibleChat(
                taskWasIncognito = false,
                visibleIsIncognito = false,
                taskSessionId = "task-session",
                visibleSessionId = "task-session"
            )
        )
        assertFalse(
            ConversationRefreshPolicy.shouldRefreshVisibleChat(
                taskWasIncognito = false,
                visibleIsIncognito = false,
                taskSessionId = "task-session",
                visibleSessionId = "other-session"
            )
        )
    }

    @Test
    fun neverLoadsASavedTaskIntoAnIncognitoScreen() {
        assertFalse(
            ConversationRefreshPolicy.shouldRefreshVisibleChat(
                taskWasIncognito = false,
                visibleIsIncognito = true,
                taskSessionId = "task-session",
                visibleSessionId = null
            )
        )
    }

    @Test
    fun replacesTheVisibleTaskPlaceholderWithItsCompletedReply() {
        val user = ChatMessage("user", "Hi", 10L)
        val placeholder = ChatMessage("assistant", "", 11L)
        val reply = ChatMessage("assistant", "Hello there", 11L)

        val result = ConversationRefreshPolicy.replaceVisibleTaskPlaceholder(
            listOf(user, placeholder),
            listOf(user, reply),
            placeholderTimestamp = 11L
        )

        assertEquals(listOf(user, reply), result)
    }

    @Test
    fun taskReconciliationPreservesOtherTurnsAndOnlyChangesItsOwnPlaceholder() {
        val earlier = ChatMessage("user", "Earlier", 1L)
        val earlierReply = ChatMessage("assistant", "Earlier answer", 2L)
        val user = ChatMessage("user", "Current", 10L)
        val placeholder = ChatMessage("assistant", "", 11L)
        val reply = ChatMessage("assistant", "Current answer", 11L)

        val result = ConversationRefreshPolicy.replaceVisibleTaskPlaceholder(
            listOf(earlier, earlierReply, user, placeholder),
            listOf(earlier, earlierReply, user, reply),
            placeholderTimestamp = 11L
        )

        assertEquals(listOf(earlier, earlierReply, user, reply), result)
    }

    @Test
    fun doesNotReconcileIntoAChatThatNoLongerContainsTheTaskPlaceholder() {
        val otherChat = listOf(ChatMessage("user", "Different chat", 20L))
        val completed = listOf(ChatMessage("assistant", "Old task result", 11L))

        assertEquals(
            null,
            ConversationRefreshPolicy.replaceVisibleTaskPlaceholder(
                otherChat,
                completed,
                placeholderTimestamp = 11L
            )
        )
    }

    @Test
    fun missingCompletedTaskMessageDoesNotReplaceTheVisiblePlaceholder() {
        val placeholder = ChatMessage("assistant", "", 11L)

        assertEquals(
            null,
            ConversationRefreshPolicy.replaceVisibleTaskPlaceholder(
                listOf(placeholder),
                emptyList(),
                placeholderTimestamp = 11L
            )
        )
    }

}
