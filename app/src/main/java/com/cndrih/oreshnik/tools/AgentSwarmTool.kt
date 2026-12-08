package com.cndrih.oreshnik.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import com.cndrih.oreshnik.data.SwarmAgentDescriptor
import com.cndrih.oreshnik.data.SwarmLifecycleEvent
import com.cndrih.oreshnik.data.SwarmLifecycleEventType
import com.cndrih.oreshnik.AppFileLogger
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

data class AgentSwarmTask(
    val id: String,
    val specialty: String,
    val objective: String,
    val context: String,
    val swarmName: String = specialty,
    val toolAccess: AgentSubagentToolAccess? = null
)

private data class AgentSwarmTaskResult(
    val task: AgentSwarmTask,
    val success: Boolean,
    val output: String
)

/**
 * Bounded parallel specialist agents. Children receive a task-scoped context and the same
 * currently enabled tool definitions as the parent, except recursive agent_swarm delegation.
 * The supplied host executor retains Oreshnik's per-tool permission, approval and workspace rules.
 */
class AgentSwarmTool(
    private val configuredMaxParallelism: () -> Int = { MAX_PARALLELISM },
    private val runSubagent: suspend (AgentSwarmTask, String) -> String
) : AgentTool {

    override val descriptor = ToolDescriptor(
        id = "agent_swarm",
        name = "Delegate parallel subagents",
        description = "For large or complex requests with at least two independent workstreams, delegate 2 to $MAX_TASKS specialist agents in parallel. Each child receives recent conversation context, its assigned task, and the same enabled Oreshnik tools as the parent (including workspace files, builds and commands, device tools, browser, web search and approved MCP tools where enabled). All tool calls go through normal Oreshnik permissions and user approvals. Children cannot recursively create more swarms. The maximum concurrency is controlled in Settings (default $MAX_PARALLELISM). Include complete task-specific facts in each task's context. Do not use for simple single-step questions.",
        permissionLabel = "Agent subtask delegation",
        requiresNetwork = true
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val rawTasks = request.arguments["tasks"]
            ?: return ToolResult(false, "Missing required 'tasks' array.", "invalid_arguments")
        val taskArray = runCatching { JSONArray(rawTasks) }.getOrElse {
            return ToolResult(false, "The 'tasks' argument must be a JSON array.", "invalid_arguments")
        }
        if (taskArray.length() !in MIN_TASKS..MAX_TASKS) {
            return ToolResult(
                false,
                "A swarm requires $MIN_TASKS to $MAX_TASKS independent tasks; received ${taskArray.length()}.",
                "invalid_arguments"
            )
        }

        val tasks = (0 until taskArray.length()).map { index ->
            val item = taskArray.optJSONObject(index)
                ?: return ToolResult(false, "Task ${index + 1} must be an object.", "invalid_arguments")
            val objective = item.optString("task").trim()
            if (objective.isBlank()) {
                return ToolResult(false, "Task ${index + 1} is missing its required 'task' objective.", "invalid_arguments")
            }
            if (objective.length > MAX_OBJECTIVE_CHARS) {
                return ToolResult(false, "Task ${index + 1} exceeds $MAX_OBJECTIVE_CHARS characters.", "invalid_arguments")
            }
            val id = item.optString("id").trim().ifBlank { "subagent-${index + 1}" }
            val specialty = item.optString("specialty").trim().ifBlank { "General analysis" }.take(80)
            val swarmName = item.optString("swarm").trim().ifBlank { specialty }.take(80)
            val safeObjective = redactSensitiveText(objective)
            val context = redactSensitiveText(item.optString("context").trim())
            if (context.length > MAX_TASK_CONTEXT_CHARS) {
                return ToolResult(false, "Task ${index + 1} context exceeds $MAX_TASK_CONTEXT_CHARS characters.", "invalid_arguments")
            }
            AgentSwarmTask(id, specialty, safeObjective, context, swarmName, request.subagentToolAccess)
        }
        if (tasks.map { it.id }.distinct().size != tasks.size) {
            return ToolResult(false, "Every subtask must have a unique id.", "invalid_arguments")
        }

        val configuredLimit = configuredMaxParallelism().coerceIn(MIN_PARALLELISM, MAX_PARALLELISM)
        val requestedLimit = request.arguments["max_parallel"]?.let { raw ->
            raw.toIntOrNull()
                ?: return ToolResult(false, "'max_parallel' must be a whole number.", "invalid_arguments")
        } ?: configuredLimit
        if (requestedLimit !in MIN_PARALLELISM..MAX_PARALLELISM) {
            return ToolResult(false, "'max_parallel' must be between $MIN_PARALLELISM and $MAX_PARALLELISM.", "invalid_arguments")
        }
        // The saved Settings value is authoritative: a model request may lower, but never raise,
        // the user's configured concurrency cap. Avoid creating more permits than actual tasks.
        val maxParallel = minOf(requestedLimit, configuredLimit, tasks.size)

        val completed = AtomicInteger(0)
        val semaphore = Semaphore(maxParallel)
        fun notifyProgress(update: ToolProgressUpdate) {
            runCatching { request.onProgress?.invoke(update) }
        }
        notifyProgress(
            ToolProgressUpdate(
                title = "Delegating to ${tasks.size} subagents",
                detail = "Running up to $maxParallel child analyses in parallel.",
                completedUnits = 0,
                totalUnits = tasks.size.toLong(),
                newOperation = true
            )
        )
        val runId = request.taskId?.takeIf { it.isNotBlank() }
        suspend fun notifySwarmEvent(
            type: SwarmLifecycleEventType,
            agent: AgentSwarmTask? = null,
            detail: String = ""
        ) {
            val callback = request.onSwarmEvent ?: return
            val id = runId ?: return
            try {
                callback(
                    SwarmLifecycleEvent(
                        runId = id,
                        type = type,
                        atEpochMillis = System.currentTimeMillis(),
                        agentId = agent?.id.orEmpty(),
                        detail = detail,
                        agents = if (type == SwarmLifecycleEventType.INITIALIZING) tasks.map {
                            SwarmAgentDescriptor(it.id, it.specialty, it.swarmName)
                        } else emptyList(),
                        maxParallelism = maxParallel
                    )
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AppFileLogger.warn(
                    "AgentSwarm",
                    "Could not persist ${type.name} lifecycle event for orchestration ${id.take(8)}.",
                    failure
                )
                // UI persistence must not prevent child model requests from running.
            }
        }
        notifySwarmEvent(SwarmLifecycleEventType.INITIALIZING)

        val results = try {
            coroutineScope {
                tasks.map { task ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            try {
                                // This event is emitted only after the task acquires a real concurrency
                                // permit and immediately before its child provider request begins.
                                notifySwarmEvent(SwarmLifecycleEventType.AGENT_STARTED, task)
                                val output = withTimeout(TASK_TIMEOUT_MS) {
                                    runSubagent(task, request.agentContext)
                                }.trim()
                                val success = output.isNotBlank()
                                notifySwarmEvent(
                                    if (success) SwarmLifecycleEventType.AGENT_COMPLETED else SwarmLifecycleEventType.AGENT_FAILED,
                                    task,
                                    if (success) "" else "The subagent returned an empty response."
                                )
                                AgentSwarmTaskResult(
                                    task = task,
                                    success = success,
                                    output = output.take(MAX_RESULT_CHARS).ifBlank { "The subagent returned an empty response." }
                                )
                            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                                notifySwarmEvent(SwarmLifecycleEventType.AGENT_FAILED, task, "Subagent timed out after ${TASK_TIMEOUT_MS / 1000} seconds.")
                                AgentSwarmTaskResult(task, false, "Subagent timed out after ${TASK_TIMEOUT_MS / 1000} seconds.")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                notifySwarmEvent(SwarmLifecycleEventType.AGENT_FAILED, task, "Subagent request failed.")
                                AgentSwarmTaskResult(
                                    task,
                                    false,
                                    "Subagent failed: ${(error.message ?: error.javaClass.simpleName).take(500)}"
                                )
                            } finally {
                                val done = completed.incrementAndGet()
                                notifyProgress(
                                    ToolProgressUpdate(
                                        title = "Subagent work completed",
                                        detail = "$done of ${tasks.size} subtasks finished.",
                                        completedUnits = done.toLong(),
                                        totalUnits = tasks.size.toLong()
                                    )
                                )
                            }
                        }
                    }
                }.awaitAll()
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                notifySwarmEvent(SwarmLifecycleEventType.ORCHESTRATION_FAILED, detail = "Swarm execution was cancelled.")
            }
            throw cancelled
        } catch (failure: Exception) {
            notifySwarmEvent(SwarmLifecycleEventType.ORCHESTRATION_FAILED, detail = "Swarm orchestration failed before all tasks finished.")
            throw failure
        }

        val successCount = results.count { it.success }
        notifySwarmEvent(
            if (successCount > 0) SwarmLifecycleEventType.ORCHESTRATION_COMPLETED else SwarmLifecycleEventType.ORCHESTRATION_FAILED,
            detail = if (successCount > 0) "All delegated tasks finished." else "All delegated tasks failed."
        )
        val output = JSONObject()
            .put("status", if (successCount == results.size) "completed" else if (successCount > 0) "partial" else "failed")
            .put("completed", successCount)
            .put("failed", results.size - successCount)
            .put("max_parallel", maxParallel)
            .put("configured_max_parallel", configuredLimit)
        val resultArray = JSONArray()
        results.forEach { result ->
            resultArray.put(
                JSONObject()
                    .put("id", result.task.id)
                    .put("specialty", result.task.specialty)
                    .put("success", result.success)
                    .put("findings", result.output)
            )
        }
        output.put("results", resultArray)
        return ToolResult(
            success = successCount > 0,
            output = output.toString(2),
            errorCode = if (successCount == 0) "subagents_failed" else null
        )
    }

    companion object {
        const val MIN_TASKS = 2
        const val MAX_TASKS = 64
        const val MIN_PARALLELISM = 1
        const val MAX_PARALLELISM = 64
        private const val TASK_TIMEOUT_MS = 120_000L
        private const val MAX_OBJECTIVE_CHARS = 4_000
        private const val MAX_TASK_CONTEXT_CHARS = 6_000
        private const val MAX_RESULT_CHARS = 4_000
        private const val MAX_CONVERSATION_CONTEXT_CHARS = 18_000
        private const val MAX_CONTEXT_MESSAGES = 16

        /** Build a bounded text-only snapshot; image/audio payloads are never forwarded to children. */
        fun extractConversationContext(messages: JSONArray): String {
            val output = StringBuilder()
            val start = (messages.length() - MAX_CONTEXT_MESSAGES).coerceAtLeast(0)
            for (index in start until messages.length()) {
                val message = messages.optJSONObject(index) ?: continue
                val role = message.optString("role").lowercase()
                if (role !in setOf("user", "assistant", "tool")) continue
                val content = message.opt("content")
                val text = when (content) {
                    is String -> content
                    is JSONArray -> buildString {
                        for (partIndex in 0 until content.length()) {
                            val part = content.optJSONObject(partIndex) ?: continue
                            when (part.optString("type")) {
                                "text" -> append(part.optString("text")).append('\n')
                                "image_url" -> append("[Image omitted from subagent context]\n")
                                "input_audio" -> append("[Audio omitted from subagent context]\n")
                            }
                        }
                    }
                    else -> ""
                }.trim()
                if (text.isBlank()) continue
                val block = "$role: ${redactSensitiveText(text)}\n\n"
                val remaining = MAX_CONVERSATION_CONTEXT_CHARS - output.length
                if (remaining <= 0) break
                output.append(block.take(remaining))
            }
            return output.toString().trim()
        }

        private fun redactSensitiveText(value: String): String {
            var redacted = value
            // Remove PEM private-key blocks before applying single-line credential patterns.
            redacted = redacted.replace(
                Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
                "[REDACTED PRIVATE KEY]"
            )
            redacted = redacted.replace(
                Regex("(?i)\\b(api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|password|passwd|secret)\\b(\\s*[:=]\\s*)([^\\s,;]+)")
            ) { match -> "${match.groupValues[1]}${match.groupValues[2]}[REDACTED]" }
            redacted = redacted.replace(Regex("\\bsk-[A-Za-z0-9_-]{16,}\\b"), "[REDACTED API KEY]")
            redacted = redacted.replace(Regex("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"), "[REDACTED ACCESS TOKEN]")
            redacted = redacted.replace(Regex("\\bAKIA[0-9A-Z]{16}\\b"), "[REDACTED AWS KEY]")
            redacted = redacted.replace(
                Regex("(?i)(https?://)[^/@\\s:]+:[^/@\\s]+@")
            ) { match -> match.groupValues[1] + "[REDACTED]@" }
            return redacted
        }
    }
}
