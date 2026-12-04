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
    }
}
