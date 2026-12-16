package com.cndrih.oreshnik.tools

/** Gives actionable diagnostics before launching Gradle inside the Ubuntu runtime. */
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
                return "$label looks like a Laravel project (artisan and composer.json were found), not a Gradle project. Use workspace_command_run with command=composer and args=[\"install\"] to install dependencies; then run Artisan with command=php and args=[\"artisan\", \"package:discover\"], followed by the task you need. PHP 8.4 and Composer run as normal Ubuntu CLI commands and may be called from Bash, Python or other child processes."
            }
            return "$label is not a Gradle project (no build.gradle, build.gradle.kts, settings.gradle or settings.gradle.kts found). Use workspace_command_run for non-Gradle project commands."
        }
        return null
    }
}
