package com.cndrih.oreshnik.agents

data class AgentProfile(
    val id: String,
    val name: String,
    val description: String = "",
    val systemPrompt: String = "You are a helpful AI assistant.",
    val model: String = "",
    val reasoningEffort: String = "inherit",
    val skillIds: Set<String> = emptySet(),
    val toolIds: Set<String> = setOf("device_info", "local_time", "device_use", "browser_use", "root_shell", "workspace_files", "workspace_build", "workspace_command", "traffic_capture", "location_context", "calendar_read", "android_layout_preview", "mcp_profile_manager", "skill_manager", "chat_attachment_files", "agent_swarm", "workspace_tool_install"),
    val updatedAt: Long = System.currentTimeMillis()
)
