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
}
