package com.cndrih.oreshnik.tools

data class ToolRequest(val arguments: Map<String, String> = emptyMap())

data class ToolResult(
    val success: Boolean,
    val output: String,
    val errorCode: String? = null,
    /** Ephemeral image data for the current model request only; never persisted in chat history. */
    val imageDataUrl: String? = null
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
