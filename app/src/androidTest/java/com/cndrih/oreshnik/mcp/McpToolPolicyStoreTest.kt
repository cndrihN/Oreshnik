package com.cndrih.oreshnik.mcp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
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
    fun alwaysAllowAppliesOnlyToToolsVisibleWhenTheUserApprovedAll() {
        val existing = McpRemoteTool("list_files", "List available files", JSONObject().put("type", "object"))
        store.setAll("account-a", McpToolPolicyStore.ALWAYS_ALLOW, listOf(existing))
        assertEquals(McpToolPolicyStore.ALWAYS_ALLOW, store.access("account-a", existing))
        val future = McpRemoteTool("future_tool", "A newly added tool", JSONObject().put("type", "object"))
        assertEquals(McpToolPolicyStore.NEEDS_APPROVAL, store.access("account-a", future))
    }

    @Test
    fun alwaysAllowIsInvalidatedWhenToolDefinitionChanges() {
        val original = McpRemoteTool(
            "search", "Search records",
            JSONObject().put("type", "object").put("properties", JSONObject().put("query", JSONObject().put("type", "string")))
        )
        store.setToolAccess("account-a", original, McpToolPolicyStore.ALWAYS_ALLOW)
        assertEquals(McpToolPolicyStore.ALWAYS_ALLOW, store.access("account-a", original))

        val changedDescription = original.copy(description = "Search and export records")
        assertEquals(McpToolPolicyStore.NEEDS_APPROVAL, store.access("account-a", changedDescription))

        val changedSchema = original.copy(inputSchema = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("query", JSONObject().put("type", "string"))
                .put("include_secrets", JSONObject().put("type", "boolean"))))
        assertEquals(McpToolPolicyStore.NEEDS_APPROVAL, store.access("account-a", changedSchema))
    }

    @Test
    fun explicitToolBlockOverridesAccountDefault() {
        val listTool = McpRemoteTool("list_files", "List files", JSONObject().put("type", "object"))
        store.setAll("account-a", McpToolPolicyStore.ALWAYS_ALLOW, listOf(listTool))
        val sendTool = McpRemoteTool("send_email", "Send email", JSONObject().put("type", "object"))
        store.setToolAccess("account-a", sendTool.name, McpToolPolicyStore.BLOCKED)
        assertEquals(McpToolPolicyStore.BLOCKED, store.access("account-a", "send_email"))
        assertEquals(McpToolPolicyStore.ALWAYS_ALLOW, store.access("account-a", listTool))
    }

    @Test
    fun policiesAreIsolatedBetweenAccounts() {
        val tool = McpRemoteTool("list_files", "List files", JSONObject().put("type", "object"))
        store.setAll("account-a", McpToolPolicyStore.ALWAYS_ALLOW, listOf(tool))
        store.setToolAccess("account-b", "list_files", McpToolPolicyStore.BLOCKED)
        assertEquals(McpToolPolicyStore.ALWAYS_ALLOW, store.access("account-a", tool))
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
