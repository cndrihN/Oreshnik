package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceCommandReservedNameTest {
    @Test
    fun installedToolsCannotShadowExistingWorkspaceOrAndroidCommands() {
        listOf(
            "git", "php", "composer", "bash", "rg", "python", "node", "gradle",
            "workspace_command", "workspace_command_run", "workspace_tool_install",
            "workspace_preview_control", "agent_swarm", "root_shell", "browser_use"
        ).forEach { name ->
            assertTrue("$name must be reserved", WorkspaceCommandTool.isReservedCommandName(name))
        }
    }

    @Test
    fun newNonConflictingCommandNamesRemainAvailableForApprovedInstalls() {
        listOf("yq", "ripgrep-extra", "custom-audit-tool").forEach { name ->
            assertFalse("$name should remain available", WorkspaceCommandTool.isReservedCommandName(name))
        }
    }
}
