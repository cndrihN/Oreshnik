package com.cndrih.oreshnik.tools

/**
 * Maps the model-facing command aliases to the internal workspace_command action schema.
 *
 * Both the parent agent and specialist agents must apply this mapping before swarm gating,
 * local approval review and dispatch. The alias is authoritative: model-supplied action
 * values must not redirect a direct command or pipeline into a different operation.
 */
internal object WorkspaceCommandToolBinding {
    fun applyExposedAction(
        exposedToolName: String,
        arguments: MutableMap<String, String>
    ) {
        when (exposedToolName) {
            "workspace_command_run" -> arguments["action"] = "run"
            "workspace_command_pipeline" -> arguments["action"] = "pipeline"
        }
    }
}
