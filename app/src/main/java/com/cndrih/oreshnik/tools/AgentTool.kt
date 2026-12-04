package com.cndrih.oreshnik.tools

import com.cndrih.oreshnik.data.Attachment

data class ToolRequest(
    val arguments: Map<String, String> = emptyMap(),
    /** Stable task identity supplied by the agent loop; never model-controlled. */
    val taskId: String? = null,
    /** Existing skills explicitly named by the user's task. */
    val allowedSkillIds: Set<String> = emptySet(),
    /** Set only by the app after an independent verification step has succeeded. */
    val verificationPassed: Boolean = false,
    /** Files explicitly attached to this exact chat task; model arguments cannot provide filesystem paths. */
    val attachments: List<Attachment> = emptyList()
)

data class ToolResult(
    val success: Boolean,
    val output: String,
    val errorCode: String? = null,
    /** Ephemeral image data for the current model request only; never persisted in chat history. */
    val imageDataUrl: String? = null,
    /** Typed, user-visible results rendered inside the assistant's reply card. */
    val richResults: List<com.cndrih.oreshnik.data.RichResult> = emptyList()
)

data class ToolDescriptor(
    val id: String,
    val name: String,
    val description: String,
    val permissionLabel: String,
    val requiresNetwork: Boolean = false
)

interface AgentTool {
    val descriptor: ToolDescriptor
    suspend fun execute(request: ToolRequest): ToolResult
}
