package com.cndrih.oreshnik.data

/**
 * Only user-authored input and assistant replies belong in imported conversation history.
 * System instructions and tool outputs are application/runtime context and must never be
 * injected from an untrusted backup file.
 */
internal object BackupMessageRolePolicy {
    private val allowedRoles = setOf("user", "assistant")

    fun isAllowed(role: String): Boolean = role in allowedRoles
}
