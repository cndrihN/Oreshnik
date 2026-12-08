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

    /**
     * Reconciles the final process-scoped task reply with the in-memory chat timeline.
     * Incognito chats have no Room copy, so only the exact placeholder created by this task
     * may be replaced. A missing placeholder means the user has moved to another chat.
     */
    fun replaceVisibleTaskPlaceholder(
        visibleMessages: List<ChatMessage>,
        completedTaskMessages: List<ChatMessage>,
        placeholderTimestamp: Long
    ): List<ChatMessage>? {
        if (placeholderTimestamp <= 0L) return null
        val completed = completedTaskMessages.lastOrNull {
            it.role == "assistant" && it.createdAt == placeholderTimestamp
        } ?: return null
        val visibleIndex = visibleMessages.indexOfFirst {
            it.role == "assistant" && it.createdAt == placeholderTimestamp
        }
        if (visibleIndex < 0) return null
        return visibleMessages.toMutableList().also { it[visibleIndex] = completed }
    }
}
