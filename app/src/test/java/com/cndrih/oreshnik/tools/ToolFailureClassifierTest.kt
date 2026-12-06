package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolFailureClassifierTest {
    @Test
    fun doesNotTreatValidationFailureAsInfrastructureFailure() {
        assertFalse(isInfrastructureToolFailure("validation_failed"))
        assertFalse(isInfrastructureToolFailure("invalid_arguments"))
        assertFalse(isInfrastructureToolFailure("permission_denied"))
        assertFalse(isInfrastructureToolFailure("browser_action_failed"))
    }

    @Test
    fun recognizesExplicitToolAndRuntimeInfrastructureFailures() {
        assertTrue(isInfrastructureToolFailure("execution_failed"))
        assertTrue(isInfrastructureToolFailure("registry_inconsistent"))
        assertTrue(isInfrastructureToolFailure("runtime_unavailable"))
        assertTrue(isInfrastructureToolFailure("tool_exception"))
    }

    @Test
    fun rejectsBlankAndUnknownBusinessErrors() {
        assertFalse(isInfrastructureToolFailure(null))
        assertFalse(isInfrastructureToolFailure(""))
        assertFalse(isInfrastructureToolFailure("not_found"))
        assertFalse(isInfrastructureToolFailure("duplicate_profile"))
        assertFalse(isInfrastructureToolFailure("profile_operation_failed"))
    }

    @Test
    fun doesNotRebuildRegistryForMcpProfileOperations() {
        assertFalse(shouldAttemptRegistryRecovery("mcp_profile_manager", "tool_internal_error"))
        assertFalse(shouldAttemptRegistryRecovery("mcp_profile_manager", "execution_failed"))
        assertFalse(shouldAttemptRegistryRecovery("mcp_profile_manager", "registry_inconsistent"))
    }

    @Test
    fun keepsRecoveryForOtherInfrastructureFailures() {
        assertTrue(shouldAttemptRegistryRecovery("workspace_command", "runtime_unavailable"))
        assertTrue(shouldAttemptRegistryRecovery("device_use", "execution_failed"))
        assertFalse(shouldAttemptRegistryRecovery("workspace_files", "invalid_arguments"))
    }

    @Test
    fun scannerInformationalFlagsDoNotRequireAuthorizedTargets() {
        assertTrue(
            WorkspaceSecurityTargetPolicy.validate("nuclei", listOf("-version"), emptyList())
                .contains("informational")
        )
        assertTrue(
            WorkspaceSecurityTargetPolicy.validate("httpx", listOf("--help"), emptyList())
                .contains("informational")
        )
    }

    @Test
    fun scannerNetworkTargetsStillRequireAuthorizedTargets() {
        val result = runCatching {
            WorkspaceSecurityTargetPolicy.validate("nuclei", listOf("-u", "https://example.com"), emptyList())
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("authorized"))
    }
}
