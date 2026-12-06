package com.cndrih.oreshnik.tools

/**
 * Pre-dispatch validation for workspace writes.
 *
 * Empty content is valid (it creates a zero-byte file); only a missing or non-string
 * content field is rejected. This check runs before the user approval dialog and tool dispatch.
 */
internal object WorkspaceFileRequestGuard {
    fun missingContentError(action: String, contentIsString: Boolean): String? {
        if (action.trim().lowercase() !in setOf("write", "stage_write") || contentIsString) return null
        return "workspace_files action=$action requires a string 'content' field. Resend the complete file contents in content; an empty string is allowed only when you intentionally want a zero-byte file. No file operation was dispatched."
    }
}
