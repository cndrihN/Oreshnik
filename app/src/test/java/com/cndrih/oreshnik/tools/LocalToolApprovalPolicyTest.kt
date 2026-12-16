package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.cndrih.oreshnik.mcp.McpToolPolicyStore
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
    @Test
    fun additionalBinaryInstallationAlwaysRequiresApproval() {
        assertTrue(LocalToolApprovalPolicy.requiresConfirmation(
            "workspace_tool_install", mapOf("name" to "rg")
        ))
        assertTrue(LocalToolApprovalPolicy.shouldPrompt(
            "workspace_tool_install",
            mapOf("name" to "rg", "url" to "https://github.com/example/rg"),
            unrestricted = true,
            askEveryCall = false
        ))
    }

    @Test
    fun unrestrictedBypassesLocalActionAndConnectorPromptsButNeverDoesNotGrantAccess() {
        assertFalse(LocalToolApprovalPolicy.shouldPrompt(
            "workspace_command", mapOf("action" to "run"),
            unrestricted = true, askEveryCall = false
        ))
        assertFalse(LocalToolApprovalPolicy.shouldPrompt(
            "workspace_files", mapOf("action" to "delete"),
            unrestricted = true, askEveryCall = false
        ))
        assertFalse(LocalToolApprovalPolicy.shouldPrompt(
            "location_context", emptyMap(),
            unrestricted = true, askEveryCall = false, connectorAccessMode = "ask"
        ))
        assertFalse(LocalToolApprovalPolicy.shouldPrompt(
            "calendar_read", emptyMap(),
            unrestricted = false, askEveryCall = false, connectorAccessMode = "never"
        ))
        assertTrue(LocalToolApprovalPolicy.shouldPrompt(
            "workspace_command", mapOf("action" to "run"),
            unrestricted = false, askEveryCall = false
        ))
        assertTrue(LocalToolApprovalPolicy.shouldPrompt(
            "location_context", emptyMap(),
            unrestricted = false, askEveryCall = false, connectorAccessMode = "ask"
        ))
        assertTrue(LocalToolApprovalPolicy.shouldPrompt(
            "device_use", mapOf("action" to "tap"),
            unrestricted = false, askEveryCall = true
        ))
    }

    @Test
    fun unrestrictedMcpPolicyBypassesHighRiskPromptDecision() {
        assertFalse(McpToolPolicyStore.requiresConfirmation(
            access = McpToolPolicyStore.NEEDS_APPROVAL,
            askEveryCall = false,
            unrestricted = true,
            highRisk = true
        ))
        assertTrue(McpToolPolicyStore.requiresConfirmation(
            access = McpToolPolicyStore.NEEDS_APPROVAL,
            askEveryCall = false,
            unrestricted = false,
            highRisk = true
        ))
        assertTrue(McpToolPolicyStore.requiresConfirmation(
            access = McpToolPolicyStore.NEEDS_APPROVAL,
            askEveryCall = true,
            unrestricted = false,
            highRisk = false
        ))
    }


    @Test
    fun destructiveUbuntuPackageOperationsAlwaysRequireFreshApproval() {
        fun request(command: String, vararg args: String) = mapOf(
            "action" to "run",
            "command" to command,
            "args" to JSONArray(args.toList()).toString()
        )

        listOf(
            request("apt", "purge", "old-package"),
            request("apt-get", "remove", "-y", "package"),
            request("apt-get", "autoremove", "-y"),
            request("apt", "full-upgrade", "-y"),
            request("apt-get", "dist-upgrade", "-y"),
            request("dpkg", "--purge", "package"),
            request("dpkg", "-r", "package"),
            request("pip", "uninstall", "package"),
            request("python3", "-m", "pip", "uninstall", "package"),
            request("npm", "uninstall", "-g", "package"),
            request("composer", "global", "remove", "vendor/package"),
            request("add-apt-repository", "ppa:example/ppa"),
            request("bash", "-lc", "apt-get purge -y package")
        ).forEach { args ->
            assertTrue(args.toString(), LocalToolApprovalPolicy.shouldPrompt(
                "workspace_command", args, unrestricted = true, askEveryCall = false
            ))
        }
    }

    @Test
    fun routineUbuntuPackageMaintenanceFollowsConfiguredApprovalMode() {
        listOf(
            mapOf("action" to "run", "command" to "apt", "args" to JSONArray(listOf("update")).toString()),
            mapOf("action" to "run", "command" to "apt", "args" to JSONArray(listOf("upgrade", "-y")).toString()),
            mapOf("action" to "run", "command" to "pip", "args" to JSONArray(listOf("install", "requests")).toString())
        ).forEach { args ->
            assertFalse(LocalToolApprovalPolicy.shouldPrompt(
                "workspace_command", args, unrestricted = true, askEveryCall = false
            ))
            assertTrue(LocalToolApprovalPolicy.shouldPrompt(
                "workspace_command", args, unrestricted = false, askEveryCall = false
            ))
        }
    }
}
