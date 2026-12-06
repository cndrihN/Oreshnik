package com.cndrih.oreshnik.tools

/** Validates required payloads for project file mutations before requesting user approval. */
internal object WorkspaceFileArgumentPolicy {
    private val contentActions = setOf("write", "stage_write")

    fun isMissingRequiredContent(action: String?, content: Any?): Boolean {
        val normalizedAction = action?.lowercase() ?: return false
        return normalizedAction in contentActions && content !is String
    }

    fun missingContentMessage(action: String?): String {
        val operation = action?.takeIf { it.isNotBlank() } ?: "write"
        return "workspace_files action=$operation requires a string 'content' field in the same tool call as action and path. " +
            "Send the complete UTF-8 contents; an empty string is valid only for an intentionally empty file."
    }
}
