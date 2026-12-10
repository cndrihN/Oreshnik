package com.cndrih.oreshnik.tools

/** Validates required payloads for project file operations before asking for user approval. */
internal object WorkspaceFileArgumentPolicy {
    private val pathActions = setOf("read", "write", "mkdir", "delete", "stage_write", "stage_delete")
    private val contentActions = setOf("write", "stage_write")

    fun isMissingRequiredPath(action: String?, path: String?): Boolean {
        val normalizedAction = action?.trim()?.lowercase() ?: return false
        return normalizedAction in pathActions && path.isNullOrBlank()
    }

    fun missingPathMessage(action: String?): String {
        val operation = action?.takeIf { it.isNotBlank() } ?: "read"
        return "workspace_files action=$operation requires a non-empty workspace-relative 'path' field. " +
            "Use the exact project-relative file or directory path. To list the workspace root, use action=list and omit path (or use '.')."
    }

    fun isMissingRequiredContent(action: String?, content: Any?): Boolean {
        val normalizedAction = action?.trim()?.lowercase() ?: return false
        return normalizedAction in contentActions && content !is String
    }

    fun missingContentMessage(action: String?): String {
        val operation = action?.takeIf { it.isNotBlank() } ?: "write"
        return "workspace_files action=$operation requires a string 'content' field in the same tool call as action and path. " +
            "Send the complete UTF-8 contents; an empty string is valid only for an intentionally empty file."
    }
}
