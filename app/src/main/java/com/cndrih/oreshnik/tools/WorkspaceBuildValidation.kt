package com.cndrih.oreshnik.tools

/** Gives actionable diagnostics before trying to execute a Gradle wrapper. */
internal object WorkspaceBuildValidation {
    fun missingPrerequisiteMessage(
        projectLabel: String,
        hasGradleDefinition: Boolean,
        hasWrapper: Boolean,
        isLaravelProject: Boolean = false
    ): String? {
        val label = projectLabel.ifBlank { "The selected workspace folder" }
        if (!hasGradleDefinition) {
            if (isLaravelProject) {
                return "$label looks like a Laravel project (artisan and composer.json were found), not a Gradle project. Use workspace_command_run with command=composer and args=[\"install\", \"--no-scripts\"] to install dependencies; then run Artisan package discovery with command=php and args=[\"artisan\", \"package:discover\"], followed by the other Artisan task you need. Composer/PHP run as embedded adapters, so call them directly rather than from bash/sh or this Gradle-only build tool. Run workspace_preview_control with action=capabilities first when the bundled Composer runtime needs extraction or repair."
            }
            return "$label is not a Gradle project (no build.gradle, build.gradle.kts, settings.gradle or settings.gradle.kts found). Use workspace_command_run for non-Gradle project commands."
        }
        if (!hasWrapper) {
            return "$label is a Gradle project, but no gradlew wrapper was found at this project root. Add a Gradle wrapper or select the folder containing gradlew."
        }
        return null
    }
}
