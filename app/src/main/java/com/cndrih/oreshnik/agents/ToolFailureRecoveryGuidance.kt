package com.cndrih.oreshnik.agents

/** App-authored recovery directions appended separately from untrusted tool output. */
internal object ToolFailureRecoveryGuidance {
    fun forToolFailure(toolName: String, errorCode: String?, repeatedCount: Int): String {
        val tool = toolName.trim().lowercase()
        val code = errorCode.orEmpty().trim().lowercase()
        val specific = when {
            code == "missing_path" -> "Correct the workspace_files call using the action-specific schema. For a root listing, use action=list and omit path. For read/write/mkdir/delete/stage actions, supply the exact non-empty workspace-relative path."
            code == "missing_content" -> "For workspace_files write or stage_write, include the complete string content in that same call. Other actions must omit content."
            code in setOf("missing_command", "unsupported_command") -> "Call workspace_preview_control action=capabilities, check the exact available command names and enabled categories, then call workspace_command_run with command and args as separate fields. Do not repeat the legacy workspace_command action=run shape."
            code == "workspace_output_outside_root" -> "The direct command tried to write outside the fixed Workspace root. Choose a relative output path inside the selected project/workspace and retry. Do not redirect projects or build/decompile/download outputs to absolute paths, shared storage, Downloads or app-private configuration folders."
            code == "runtime_missing" -> "The required Ubuntu runtime is missing or not installed. Use workspace_tool_install only for an individual tool; for the Ubuntu rootfs, open Settings > Ubuntu Linux runtime, complete the verified runtime installation, confirm the downloaded archive SHA-256 matches the published checksum, then run the runtime probe and workspace_preview_control action=capabilities. Do not issue the same call unchanged."
            code == "tool_install_failed" -> "Inspect the installer error, verify the vendor-published SHA-256 before extracting or executing any download, confirm archive_format matches the actual archive, and confirm the binary targets the device Android ABI (normally arm64-v8a) or use the Ubuntu ARM64 package. Run the declared test_args probe after installation; do not bypass checksum or ABI validation."
            code in setOf("command_unavailable", "tool_not_found") -> "Inspect workspace_preview_control action=capabilities and confirm the command is not installed or category-disabled. For Ubuntu packages, use apt-cache search/show to identify the correct package, request the normal approval, then run apt-get update/install through workspace_command_run or workspace_command_pipeline. For Python dependencies, use the project's .venv and its pip. After installation, verify with --version and refresh capabilities. Do not download a parallel Android/Bionic executable."
            tool == "workspace_files" -> "Refresh discovery with workspace_files action=list, read the exact target file, and correct the action/path arguments. Do not assume the mirror contains a path until the tool confirms it."
            tool == "workspace_command_run" || tool == "workspace_command_pipeline" -> "Inspect capabilities and the exact command help/version output. Correct command and argument boundaries; use workspace_command_pipeline roles diagnose, repair and verify for multi-step recovery."
            tool == "workspace_build" -> "Inspect the selected project root, Gradle build files, SDK/runtime capabilities and the complete build error. A Gradle wrapper is optional when a compatible system Gradle is installed. Repair the actual missing prerequisite or project configuration, then rerun the relevant test/build task."
            else -> "Read the exact error and current tool schema, inspect the relevant state with a different read-only diagnostic, correct the arguments or runtime, and verify the result independently."
        }
        val escalation = if (repeatedCount >= 2) {
            " This failure has repeated; do not issue the same call unchanged. Use a different diagnostic or repair strategy, preserve existing files, and continue while the task budget remains."
        } else {
            " Never claim success until an independent verification confirms it."
        }
        return "Diagnose and repair rather than stopping after a fixed number of failures. $specific$escalation"
    }
}
