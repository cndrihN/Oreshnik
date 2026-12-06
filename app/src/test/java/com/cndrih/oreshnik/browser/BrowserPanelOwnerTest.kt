package com.cndrih.oreshnik.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPanelOwnerTest {
    @Test
    fun regularBrowserBelongsOnlyToItsOriginatingConversation() {
        val owner = BrowserPanelOwner(
            sessionId = "session-a",
            incognito = false,
            placeholderTimestamp = 100L
        )

        assertTrue(owner.belongsToVisibleConversation("session-a", false, emptySet()))
        assertFalse(owner.belongsToVisibleConversation("session-b", false, emptySet()))
        assertFalse(owner.belongsToVisibleConversation(null, true, setOf(100L)))
    }

    @Test
    fun incognitoBrowserRequiresItsOriginalLivePlaceholder() {
        val owner = BrowserPanelOwner(
            sessionId = null,
            incognito = true,
            placeholderTimestamp = 200L
        )

        assertTrue(owner.belongsToVisibleConversation(null, true, setOf(200L)))
        assertFalse(owner.belongsToVisibleConversation(null, true, setOf(201L)))
        assertFalse(owner.belongsToVisibleConversation(null, false, setOf(200L)))
    }

    @Test
    fun manuallyOpenedBrowserIsScopedToTheConversationWithoutAnAiPlaceholder() {
        val regular = BrowserPanelOwner("session-a", false, null)
        val incognito = BrowserPanelOwner(null, true, null)

        assertTrue(regular.belongsToVisibleConversation("session-a", false, emptySet()))
        assertFalse(regular.belongsToVisibleConversation("session-b", false, emptySet()))
        assertTrue(incognito.belongsToVisibleConversation(null, true, emptySet()))
        assertFalse(incognito.belongsToVisibleConversation(null, false, emptySet()))
    }

    @Test
    fun browserOwnershipIsUniquePerAgentTaskEvenWithinOneSession() {
        val firstTurn = BrowserPanelOwner("session-a", false, 300L)
        val secondTurn = BrowserPanelOwner("session-a", false, 301L)

        assertNotEquals(firstTurn, secondTurn)
        assertTrue(firstTurn.belongsToVisibleConversation("session-a", false, emptySet()))
        assertTrue(secondTurn.belongsToVisibleConversation("session-a", false, emptySet()))
    }
}
