package com.cndrih.oreshnik.mcp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class McpToolPolicyStoreTest {
    private lateinit var store: McpToolPolicyStore

    @Before
    fun resetPolicies() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("mcp_tool_policies", Context.MODE_PRIVATE)
            .edit().clear().commit()
        store = McpToolPolicyStore(context)
    }

    @Test
    fun newAndUnclassifiedToolsRequireApprovalRegardlessOfName() {
        assertEquals(McpToolPolicyStore.NEEDS_APPROVAL, store.access("account-a", "list_files"))
        assertEquals(McpToolPolicyStore.NEEDS_APPROVAL, store.access("account-a", "get_profile"))
        assertEquals(McpToolPolicyStore.NEEDS_APPROVAL, store.access("account-a", "unknown_operation"))
    }

    @Test
    fun explicitAccountDefaultAppliesToFutureTools() {
        store.setAll("account-a", McpToolPolicyStore.ALWAYS_ALLOW)
        assertEquals(McpToolPolicyStore.ALWAYS_ALLOW, store.access("account-a", "list_files"))
        assertEquals(McpToolPolicyStore.ALWAYS_ALLOW, store.access("account-a", "future_tool"))
    }

    @Test
    fun explicitToolBlockOverridesAccountDefault() {
        store.setAll("account-a", McpToolPolicyStore.ALWAYS_ALLOW)
        store.setToolAccess("account-a", "send_email", McpToolPolicyStore.BLOCKED)
        assertEquals(McpToolPolicyStore.BLOCKED, store.access("account-a", "send_email"))
        assertEquals(McpToolPolicyStore.ALWAYS_ALLOW, store.access("account-a", "list_files"))
    }

    @Test
    fun policiesAreIsolatedBetweenAccounts() {
        store.setAll("account-a", McpToolPolicyStore.ALWAYS_ALLOW)
        store.setToolAccess("account-b", "list_files", McpToolPolicyStore.BLOCKED)
        assertEquals(McpToolPolicyStore.ALWAYS_ALLOW, store.access("account-a", "list_files"))
        assertEquals(McpToolPolicyStore.BLOCKED, store.access("account-b", "list_files"))
        assertEquals(McpToolPolicyStore.NEEDS_APPROVAL, store.access("account-c", "list_files"))
    }

    @Test
    fun settingDefaultClearsOldPerToolOverrides() {
        store.setToolAccess("account-a", "list_files", McpToolPolicyStore.BLOCKED)
        store.setAll("account-a", McpToolPolicyStore.NEEDS_APPROVAL)
        assertEquals(McpToolPolicyStore.NEEDS_APPROVAL, store.access("account-a", "list_files"))
    }

    @Test
    fun globalAskEveryCallOverridesAccountAlwaysAllow() {
        assertEquals(true, McpToolPolicyStore.requiresConfirmation(
            McpToolPolicyStore.ALWAYS_ALLOW, askEveryCall = true, unrestricted = false, highRisk = false
        ))
    }

    @Test
    fun globalUnrestrictedSkipsOrdinaryAskButNeverOverridesSensitiveRisk() {
        assertEquals(false, McpToolPolicyStore.requiresConfirmation(
            McpToolPolicyStore.NEEDS_APPROVAL, askEveryCall = false, unrestricted = true, highRisk = false
        ))
        assertEquals(true, McpToolPolicyStore.requiresConfirmation(
            McpToolPolicyStore.ALWAYS_ALLOW, askEveryCall = false, unrestricted = true, highRisk = true
        ))
    }

    @Test
    fun recommendedModeHonorsPerToolPolicy() {
        assertEquals(true, McpToolPolicyStore.requiresConfirmation(
            McpToolPolicyStore.NEEDS_APPROVAL, askEveryCall = false, unrestricted = false, highRisk = false
        ))
        assertEquals(false, McpToolPolicyStore.requiresConfirmation(
            McpToolPolicyStore.ALWAYS_ALLOW, askEveryCall = false, unrestricted = false, highRisk = false
        ))
    }
}
