package com.cndrih.oreshnik.agents

import org.junit.Assert.assertTrue
import org.junit.Test

class ToolFailureRecoveryGuidanceTest {
    @Test
    fun missingWorkspaceFilePathSuggestsCorrectActionSpecificArguments() {
        val hint = ToolFailureRecoveryGuidance.forToolFailure("workspace_files", "missing_path", 1)
        assertTrue(hint.contains("action=list"))
        assertTrue(hint.contains("workspace-relative path"))
    }

    @Test
    fun missingCommandSuggestsCapabilitiesAndCorrectDirectCommandSchema() {
        val hint = ToolFailureRecoveryGuidance.forToolFailure("workspace_command_run", "missing_command", 1)
        assertTrue(hint.contains("capabilities"))
        assertTrue(hint.contains("command and args as separate fields"))
    }

    @Test
    fun missingRuntimeSuggestsVerifiedInstallAndTest() {
        val hint = ToolFailureRecoveryGuidance.forToolFailure("workspace_command_run", "runtime_missing", 2)
        assertTrue(hint.contains("workspace_tool_install"))
        assertTrue(hint.contains("SHA-256"))
        assertTrue(hint.lowercase().contains("do not issue the same call unchanged"))
    }

    @Test
    fun installerFailureGuidesChecksumArchiveAbiAndProbeRepair() {
        val hint = ToolFailureRecoveryGuidance.forToolFailure("workspace_tool_install", "tool_install_failed", 2)
        assertTrue(hint.contains("vendor-published SHA-256"))
        assertTrue(hint.contains("archive_format"))
        assertTrue(hint.contains("Android ABI"))
        assertTrue(hint.contains("test_args"))
    }

    @Test
    fun outputOutsideWorkspaceSuggestsRelativeWorkspaceDestination() {
        val hint = ToolFailureRecoveryGuidance.forToolFailure("workspace_command_run", "workspace_output_outside_root", 1)
        assertTrue(hint.contains("fixed Workspace root"))
        assertTrue(hint.contains("relative output path"))
    }

    @Test
    fun repeatedGenericFailureRequiresAnAlternativeDiagnosticStrategy() {
        val hint = ToolFailureRecoveryGuidance.forToolFailure("workspace_command_pipeline", "command_failed", 4)
        assertTrue(hint.lowercase().contains("do not issue the same call unchanged"))
        assertTrue(hint.lowercase().contains("different diagnostic or repair strategy"))
    }
}
