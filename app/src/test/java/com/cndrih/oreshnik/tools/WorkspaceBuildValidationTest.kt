package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceBuildValidationTest {
    @Test
    fun detectsNonGradleWorkspaceBeforeCheckingForWrapper() {
        val message = WorkspaceBuildValidation.missingPrerequisiteMessage(
            "beat_light", hasGradleDefinition = false, hasWrapper = false
        )
        assertEquals(true, message?.contains("beat_light is not a Gradle project"))
    }

    @Test
    fun distinguishesGradleProjectWithMissingWrapper() {
        val message = WorkspaceBuildValidation.missingPrerequisiteMessage(
            "chat-app", hasGradleDefinition = true, hasWrapper = false
        )
        assertEquals(true, message?.contains("Gradle project, but no gradlew wrapper"))
    }

    @Test
    fun acceptsGradleProjectWithWrapper() {
        assertNull(
            WorkspaceBuildValidation.missingPrerequisiteMessage(
                "chat-app", hasGradleDefinition = true, hasWrapper = true
            )
        )
    }

    @Test
    fun routesLaravelProjectToEmbeddedComposerAndArtisanTools() {
        val message = WorkspaceBuildValidation.missingPrerequisiteMessage(
            "laravel-app",
            hasGradleDefinition = false,
            hasWrapper = false,
            isLaravelProject = true
        )

        assertEquals(true, message?.contains("Laravel project"))
        assertEquals(true, message?.contains("command=composer"))
        assertEquals(true, message?.contains("args=[\\\"install\\\"]"))
        assertEquals(true, message?.contains("command=php"))
        assertEquals(true, message?.contains("action=capabilities"))
    }
}
