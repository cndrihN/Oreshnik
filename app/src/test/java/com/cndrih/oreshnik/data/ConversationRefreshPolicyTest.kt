package com.cndrih.oreshnik.data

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
}
