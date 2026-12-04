package com.cndrih.oreshnik.data

/**
 * Guards refreshes that replace the visible timeline with the active persisted Room conversation.
 *
 * Incognito messages deliberately exist only in the current in-memory chat. Loading a saved
 * conversation while incognito is active would erase the user's current request and response.
 */
internal object ConversationRefreshPolicy {
    fun shouldReloadFromRoom(isIncognito: Boolean): Boolean = !isIncognito

    fun shouldRefreshVisibleChat(
        taskWasIncognito: Boolean,
        visibleIsIncognito: Boolean,
        taskSessionId: String?,
        visibleSessionId: String?
    ): Boolean = if (taskWasIncognito) {
        visibleIsIncognito
    } else {
        !visibleIsIncognito && !taskSessionId.isNullOrBlank() && taskSessionId == visibleSessionId
    }
}
