package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalToolApprovalPolicyTest {
    @Test
    fun promptsForWorkspaceCommandsBuildsAndFileMutations() {
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_command", mapOf("action" to "run")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_command", mapOf("action" to "pipeline")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_build", mapOf("task" to "assembleDebug")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_build", mapOf("task" to "tasks")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_files", mapOf("action" to "write")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_files", mapOf("action" to "delete")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_files", mapOf("action" to "rename")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_files", mapOf("action" to "stage_write")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_files", mapOf("action" to "stage_delete")))
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation("workspace_files", mapOf("action" to "discard_changes")))
    }

    @Test
    fun doesNotPromptForReadOnlyWorkspaceActions() {
        assertFalse(LocalToolApprovalPolicy.requiresConfirmation("workspace_command", mapOf("action" to "capabilities")))
        assertFalse(LocalToolApprovalPolicy.requiresConfirmation("workspace_files", mapOf("action" to "read")))
        assertFalse(LocalToolApprovalPolicy.requiresConfirmation("workspace_files", mapOf("action" to "list")))
        assertFalse(LocalToolApprovalPolicy.requiresConfirmation("workspace_preview_control", mapOf("action" to "preview_status")))
    }

    @Test
    fun promptsForBrowserInteractionsThatCanSubmitOrPersistChanges() {
        listOf("click", "tap", "click_link", "fill_field", "select_option", "toggle_checkbox", "type_text", "download", "download_link")
            .forEach { action ->
                assertTrue(action, LocalToolApprovalPolicy.requiresConfirmation("browser_use", mapOf("action" to action)))
            }
    }

    @Test
    fun onlyPassiveBrowserInspectionAvoidsConfirmation() {
        listOf("inspect", "extract_page", "screenshot").forEach { action ->
            assertFalse(action, LocalToolApprovalPolicy.requiresConfirmation("browser_use", mapOf("action" to action)))
        }
        listOf("search", "open", "navigate", "new_tab", "back", "forward", "reload", "unknown_future_action")
            .forEach { action ->
                assertTrue(action, LocalToolApprovalPolicy.requiresConfirmation("browser_use", mapOf("action" to action)))
            }
    }

    @Test
    fun deviceUseMutationsAndUnknownActionsRequireConfirmation() {
        listOf("read_tree", "find_node").forEach { action ->
            assertFalse(action, LocalToolApprovalPolicy.requiresConfirmation("device_use", mapOf("action" to action)))
        }
        listOf("tap", "swipe", "click_node", "type_text", "launch_app", "screenshot", "unknown_future_action")
            .forEach { action ->
                assertTrue(action, LocalToolApprovalPolicy.requiresConfirmation("device_use", mapOf("action" to action)))
            }
    }

    @Test
    fun promptsForAdditionalMcpMutationVerbsEvenWithoutAnnotations() {
        listOf("push", "post", "put", "insert", "reply", "comment", "close", "reset", "kill")
            .forEach { verb ->
                assertTrue(verb, McpToolRiskPolicy.requiresConfirmation(verb, emptyList(), false))
                assertTrue(verb, McpToolRiskPolicy.requiresConfirmation("repository", listOf(verb), false))
            }
    }

    @Test
    fun mcpRiskPolicyKeepsReadOperationsUnflaggedUnlessAnnotated() {
        assertFalse(McpToolRiskPolicy.requiresConfirmation("list_files", listOf("read"), false))
        assertTrue(McpToolRiskPolicy.requiresConfirmation("read", emptyList(), true))
    }
}
