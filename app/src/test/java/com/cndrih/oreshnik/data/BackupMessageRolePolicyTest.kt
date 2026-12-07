package com.cndrih.oreshnik.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupMessageRolePolicyTest {
    @Test
    fun allowsOnlyUserAndAssistantConversationMessages() {
        assertTrue(BackupMessageRolePolicy.isAllowed("user"))
        assertTrue(BackupMessageRolePolicy.isAllowed("assistant"))
        listOf("system", "tool", "developer", "function", "", "USER", "Assistant")
            .forEach { role -> assertFalse("Must reject imported role: $role", BackupMessageRolePolicy.isAllowed(role)) }
    }
}
