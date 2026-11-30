package com.cndrih.oreshnik.data

data class ConversationSession(
    val id: String,
    val title: String,
    val agentId: String,
    val messages: List<ChatMessage> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
