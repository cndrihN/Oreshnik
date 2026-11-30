package com.cndrih.oreshnik.data

data class ChatMessage(val role: String, val content: String, val createdAt: Long = System.currentTimeMillis()) {
    companion object {
        /** Prefix of the assistant bubble shown when a request fails. */
        const val REQUEST_ERROR_PREFIX = "Request error: "
        /** Text of the assistant bubble shown when the user pressed Stop. */
        const val TASK_STOPPED = "Task stopped by you."
    }

    /**
     * True for app-generated status notices ("Request error: ...", "Task stopped by you."). They are shown to the
     * user but must never be replayed to the model as if the assistant had said them.
     */
    val isTransientNotice: Boolean
        get() = role == "assistant" && (content.startsWith(REQUEST_ERROR_PREFIX) || content == TASK_STOPPED)
}
