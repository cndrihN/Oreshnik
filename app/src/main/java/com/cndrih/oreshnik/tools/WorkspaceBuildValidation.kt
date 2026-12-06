package com.cndrih.oreshnik.tools

/** Gives actionable diagnostics before trying to execute a Gradle wrapper. */
internal object WorkspaceBuildValidation {
    fun missingPrerequisiteMessage(
        projectLabel: String,
        hasGradleDefinition: Boolean,
        hasWrapper: Boolean
    ): String? {
        val label = projectLabel.ifBlank { "The selected workspace folder" }
        if (!hasGradleDefinition) {
            return "$label is not a Gradle project (no build.gradle, build.gradle.kts, settings.gradle or settings.gradle.kts found). Use workspace_command_run for non-Gradle project commands."
        }
        if (!hasWrapper) {
            return "$label is a Gradle project, but no gradlew wrapper was found at this project root. Add a Gradle wrapper or select the folder containing gradlew."
        }
        return null
    }
}
