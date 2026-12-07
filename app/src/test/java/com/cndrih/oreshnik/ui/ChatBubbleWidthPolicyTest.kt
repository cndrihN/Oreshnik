package com.cndrih.oreshnik.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatBubbleWidthPolicyTest {
    @Test
    fun uses82PercentOfTheAvailableChatArea() {
        assertEquals(295, ChatBubbleWidthPolicy.maxWidthPx(360))
        assertEquals(492, ChatBubbleWidthPolicy.maxWidthPx(600))
    }

    @Test
    fun maximumNeverExceedsAvailableWidth() {
        val availableWidth = 1_080
        val maxWidth = ChatBubbleWidthPolicy.maxWidthPx(availableWidth)

        assertTrue(maxWidth <= availableWidth)
        assertEquals(885, maxWidth)
    }

    @Test
    fun emptyAvailableWidthProducesZero() {
        assertEquals(0, ChatBubbleWidthPolicy.maxWidthPx(0))
        assertEquals(0, ChatBubbleWidthPolicy.maxWidthPx(-20))
    }
}
