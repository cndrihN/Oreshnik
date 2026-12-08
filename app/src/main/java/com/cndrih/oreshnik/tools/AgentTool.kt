package com.cndrih.oreshnik.tools

import com.cndrih.oreshnik.data.Attachment
import org.json.JSONArray
import org.json.JSONObject
import com.cndrih.oreshnik.data.SwarmLifecycleEvent

/** Progress from a long-running tool. Counts are optional; unknown progress stays indeterminate. */
data class ToolProgressUpdate(
    val title: String,
    val detail: String = "",
    val completedUnits: Long? = null,
    val totalUnits: Long? = null,
    val etaMillis: Long? = null,
    /** Starts a fresh ETA/percentage window for a new operation with the same display title. */
    val newOperation: Boolean = false
)

data class ToolRequest(
    val arguments: Map<String, String> = emptyMap(),
    /** Stable task identity supplied by the agent loop; never model-controlled. */
    val taskId: String? = null,
    /** Existing skills explicitly named by the user's task. */
    val allowedSkillIds: Set<String> = emptySet(),
    /** Set only by the app after an independent verification step has succeeded. */
    val verificationPassed: Boolean = false,
    /** Files explicitly attached to this exact chat task; model arguments cannot provide filesystem paths. */
    val attachments: List<Attachment> = emptyList(),
    /** App-owned callback; tool arguments cannot override or invoke it. */
    val onProgress: ((ToolProgressUpdate) -> Unit)? = null,
    /** Bounded text-only transcript context for delegated specialist agents. */
    val agentContext: String = "",
    /** Actual lifecycle events emitted by the real swarm orchestrator. */
    val onSwarmEvent: (suspend (SwarmLifecycleEvent) -> Unit)? = null,
    /** Tool definitions and a host-controlled, permission-checked executor for specialist children. */
    val subagentToolAccess: AgentSubagentToolAccess? = null
)

/**
 * Narrow capability hand-off for real specialist children. Definitions are produced from the
 * active agent's currently enabled tools; execution remains in the host Activity so normal
 * permissions, confirmations, MCP policy and workspace-folder confinement still apply.
 */
data class AgentSubagentToolAccess(
    val definitions: JSONArray,
    /** Same system/tool guidance as the parent task, excluding credentials and request payloads. */
    val systemContext: String = "",
    val supportsVision: Boolean = false,
    val onLifecycleEvent: (suspend (SwarmLifecycleEvent) -> Unit)? = null,
    val execute: suspend (subagentId: String, exposedToolName: String, arguments: JSONObject) -> ToolResult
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
