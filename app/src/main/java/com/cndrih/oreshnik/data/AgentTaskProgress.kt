package com.cndrih.oreshnik.data

/** Ephemeral UI state for the active assistant operation. It is process-scoped, not chat history. */
data class AgentTaskProgress(
    val placeholderTimestamp: Long,
    val title: String,
    val detail: String,
    val percent: Int? = null,
    val etaMillis: Long? = null,
    val startedAtElapsedRealtime: Long,
    val updatedAtElapsedRealtime: Long
)
