package com.cndrih.oreshnik.data

/**
 * Event-driven state for one invocation of the real agent_swarm tool.
 * The values describe delegated model requests only; they are never synthesized by the UI.
 */
enum class SwarmOrchestrationStatus { IDLE, INITIALIZING, RUNNING, PAUSED, COMPLETED, FAILED }
enum class SwarmAgentStatus { RECRUITED, RUNNING, COMPLETED, FAILED }
enum class SwarmGroupStatus { WAITING, RUNNING, COMPLETED, FAILED }

enum class SwarmLifecycleEventType {
    INITIALIZING,
    AGENT_STARTED,
    AGENT_COMPLETED,
    AGENT_FAILED,
    AGENT_TOOL_STARTED,
    AGENT_TOOL_COMPLETED,
    AGENT_TOOL_FAILED,
    ORCHESTRATION_COMPLETED,
    ORCHESTRATION_FAILED
}

data class SwarmAgentDescriptor(
    val id: String,
    val specialty: String,
    val swarmName: String
)

/** Timestamped at the actual orchestration callback boundary. */
data class SwarmLifecycleEvent(
    val runId: String,
    val type: SwarmLifecycleEventType,
    val atEpochMillis: Long,
    val agentId: String = "",
    val detail: String = "",
    val toolName: String = "",
    val agents: List<SwarmAgentDescriptor> = emptyList(),
    val maxParallelism: Int = 1,
    /** Parent task identity; runId uniquely identifies this individual swarm invocation. */
    val taskRunId: String = ""
)

data class SwarmAgentExecution(
    val id: String,
    val specialty: String,
    val swarmId: String,
    val swarmName: String,
    val status: SwarmAgentStatus = SwarmAgentStatus.RECRUITED,
    val startedAt: Long? = null,
    val startedElapsedRealtime: Long? = null,
    val completedAt: Long? = null,
    val completedElapsedRealtime: Long? = null
)

data class SwarmGroupExecution(
    val id: String,
    val name: String,
    val agentIds: List<String>,
    val status: SwarmGroupStatus = SwarmGroupStatus.WAITING,
    val startedAt: Long? = null,
    val completedAt: Long? = null
)

data class SwarmActivityEvent(
    val at: Long,
    val kind: String,
    val message: String
)

data class SwarmExecutionSnapshot(
    val runId: String,
    val conversationId: String,
    val placeholderTimestamp: Long,
    val status: SwarmOrchestrationStatus,
    val orchestrationStartedAt: Long? = null,
    val orchestrationStartedElapsedRealtime: Long? = null,
    val bootTimeEpochAtStart: Long? = null,
    val orchestrationCompletedAt: Long? = null,
    val orchestrationCompletedElapsedRealtime: Long? = null,
    val maxParallelism: Int = 1,
    val agents: List<SwarmAgentExecution> = emptyList(),
    val swarms: List<SwarmGroupExecution> = emptyList(),
    val liveActivityEvents: List<SwarmActivityEvent> = emptyList()
) {
    val orchestrationRunId: String get() = runId
    val orchestrationStatus: SwarmOrchestrationStatus get() = status
    val swarmExecutionStates: List<SwarmGroupExecution> get() = swarms
    val recruitedAgentCount: Int get() = agents.size
    val activeAgentCount: Int get() = agents.count { it.status == SwarmAgentStatus.RUNNING }
    val completedAgentCount: Int get() = agents.count { it.status == SwarmAgentStatus.COMPLETED }
    val failedAgentCount: Int get() = agents.count { it.status == SwarmAgentStatus.FAILED }
    val waitingAgentCount: Int get() = agents.count { it.status == SwarmAgentStatus.RECRUITED }
    val activeSwarmCount: Int get() = swarms.count { it.status == SwarmGroupStatus.RUNNING }
    val overallProgress: Int?
        get() = if (agents.isEmpty()) null else {
            ((completedAgentCount + failedAgentCount) * 100 / agents.size).coerceIn(0, 100)
        }

    fun elapsedDurationMillis(
        nowElapsedRealtime: Long,
        nowEpochMillis: Long,
        currentBootTimeEpoch: Long
    ): Long {
        val startedAt = orchestrationStartedAt ?: return 0L
        val startedElapsed = orchestrationStartedElapsedRealtime
        val sameBoot = bootTimeEpochAtStart?.let { kotlin.math.abs(it - currentBootTimeEpoch) < 120_000L } == true
        if (sameBoot && startedElapsed != null) {
            val endElapsed = orchestrationCompletedElapsedRealtime ?: nowElapsedRealtime
            if (endElapsed >= startedElapsed) return endElapsed - startedElapsed
        }
        val endEpoch = orchestrationCompletedAt ?: nowEpochMillis
        return (endEpoch - startedAt).coerceAtLeast(0L)
    }

    fun swarmProgress(swarm: SwarmGroupExecution): Int {
        val members = agents.filter { it.swarmId == swarm.id }
        if (members.isEmpty()) return 0
        val settled = members.count {
            it.status == SwarmAgentStatus.COMPLETED || it.status == SwarmAgentStatus.FAILED
        }
        return (settled * 100 / members.size).coerceIn(0, 100)
    }

    /** ETA is intentionally unavailable until real child execution durations have been observed. */
    fun estimatedRemainingMillis(): Long? {
        val samples = agents.mapNotNull { agent ->
            val start = agent.startedAt
            val end = agent.completedAt
            if (start != null && end != null && end >= start) end - start else null
        }
        val remaining = waitingAgentCount + activeAgentCount
        if (remaining == 0) return 0L
        if (samples.isEmpty()) return null
        val averageDuration = samples.average().toLong().coerceAtLeast(1_000L)
        return (averageDuration * remaining / maxParallelism.coerceAtLeast(1)).coerceAtLeast(1_000L)
    }
}

/**
 * Pure reducer shared by the orchestrator, persistence layer and UI tests.
 * A RUNNING timestamp is assigned only on the first AGENT_STARTED event.
 */
object SwarmExecutionReducer {
    fun reduce(
        current: SwarmExecutionSnapshot?,
        conversationId: String,
        placeholderTimestamp: Long,
        event: SwarmLifecycleEvent,
        eventElapsedRealtime: Long,
        bootTimeEpoch: Long
    ): SwarmExecutionSnapshot? {
        if (event.type == SwarmLifecycleEventType.INITIALIZING) {
            // Ignore a duplicate initialization for this invocation; accept the next swarm call
            // in the same parent task by replacing the current visible execution snapshot.
            if (current?.runId == event.runId) return current
            val agents = event.agents.map { descriptor ->
                val rawGroupName = descriptor.swarmName.ifBlank { descriptor.specialty.ifBlank { "Specialist" } }
                val groupName = rawGroupName.replace(Regex("(?i)\\s+swarm$"), "").trim().ifBlank { "Specialist" }
                val canonicalName = groupName.lowercase(java.util.Locale.ROOT)
                val slug = canonicalName.replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-')
                    .ifBlank { "specialist" }.take(42)
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonicalName.toByteArray(Charsets.UTF_8))
                    .take(4).joinToString("") { byte -> "%02x".format(byte) }
                val groupId = "$slug-$digest"
                SwarmAgentExecution(
                    id = descriptor.id,
                    specialty = descriptor.specialty,
                    swarmId = groupId,
                    swarmName = groupName
                )
            }
            val groups = agents.groupBy { it.swarmId }.map { (id, members) ->
                SwarmGroupExecution(id, members.first().swarmName, members.map { it.id })
            }
            val groupEvents = groups.map { group ->
                SwarmActivityEvent(event.atEpochMillis, "recruited", "${group.name} Swarm recruited (${group.agentIds.size} agents)")
            }
            return SwarmExecutionSnapshot(
                runId = event.runId,
                conversationId = conversationId,
                placeholderTimestamp = placeholderTimestamp,
                status = SwarmOrchestrationStatus.INITIALIZING,
                maxParallelism = event.maxParallelism.coerceAtLeast(1),
                agents = agents,
                swarms = groups,
                liveActivityEvents = (listOf(
                    SwarmActivityEvent(
                        event.atEpochMillis,
                        "recruited",
                        "${agents.size} agents recruited across ${groups.size} swarms"
                    )
                ) + groupEvents).takeLast(MAX_ACTIVITY_EVENTS)
            )
        }

        val snapshot = current ?: return null
        if (snapshot.runId != event.runId || snapshot.status in TERMINAL_STATUSES) return snapshot

        var agents = snapshot.agents
        var groups = snapshot.swarms
        var status = snapshot.status
        var startedAt = snapshot.orchestrationStartedAt
        var startedElapsed = snapshot.orchestrationStartedElapsedRealtime
        var bootEpoch = snapshot.bootTimeEpochAtStart
        var completedAt = snapshot.orchestrationCompletedAt
        var completedElapsed = snapshot.orchestrationCompletedElapsedRealtime
        val newEvents = mutableListOf<SwarmActivityEvent>()

        when (event.type) {
            SwarmLifecycleEventType.AGENT_STARTED -> {
                val agent = agents.firstOrNull { it.id == event.agentId } ?: return snapshot
                if (agent.status != SwarmAgentStatus.RECRUITED) return snapshot
                val group = groups.firstOrNull { it.id == agent.swarmId }
                val firstGroupAgent = group?.status == SwarmGroupStatus.WAITING
                agents = agents.map {
                    if (it.id == agent.id) it.copy(
                        status = SwarmAgentStatus.RUNNING,
                        startedAt = event.atEpochMillis,
                        startedElapsedRealtime = eventElapsedRealtime
                    ) else it
                }
                groups = groups.map {
                    if (it.id == agent.swarmId) it.copy(
                        status = SwarmGroupStatus.RUNNING,
                        startedAt = it.startedAt ?: event.atEpochMillis
                    ) else it
                }
                if (startedAt == null) {
                    startedAt = event.atEpochMillis
                    startedElapsed = eventElapsedRealtime
                    bootEpoch = bootTimeEpoch
                }
                status = SwarmOrchestrationStatus.RUNNING
                newEvents += SwarmActivityEvent(
                    event.atEpochMillis,
                    if (firstGroupAgent) "swarm_started" else "agent_started",
                    if (firstGroupAgent) "${agent.swarmName} Swarm started" else "${agent.id} started in ${agent.swarmName} Swarm"
                )
            }
            SwarmLifecycleEventType.AGENT_COMPLETED,
            SwarmLifecycleEventType.AGENT_FAILED -> {
                val agent = agents.firstOrNull { it.id == event.agentId } ?: return snapshot
                if (agent.status != SwarmAgentStatus.RUNNING) return snapshot
                val success = event.type == SwarmLifecycleEventType.AGENT_COMPLETED
                agents = agents.map {
                    if (it.id == agent.id) it.copy(
                        status = if (success) SwarmAgentStatus.COMPLETED else SwarmAgentStatus.FAILED,
                        completedAt = event.atEpochMillis,
                        completedElapsedRealtime = eventElapsedRealtime
                    ) else it
                }
                newEvents += SwarmActivityEvent(
                    event.atEpochMillis,
                    if (success) "agent_completed" else "agent_failed",
                    if (success) "${agent.id} completed in ${agent.swarmName} Swarm"
                    else "${agent.id} failed in ${agent.swarmName} Swarm"
                )
                groups = groups.map { oldGroup ->
                    if (oldGroup.id != agent.swarmId) oldGroup else {
                        val members = agents.filter { it.swarmId == oldGroup.id }
                        val settled = members.all {
                            it.status == SwarmAgentStatus.COMPLETED || it.status == SwarmAgentStatus.FAILED
                        }
                        if (!settled) oldGroup else {
                            val groupStatus = if (members.any { it.status == SwarmAgentStatus.COMPLETED }) {
                                SwarmGroupStatus.COMPLETED
                            } else SwarmGroupStatus.FAILED
                            newEvents += SwarmActivityEvent(
                                event.atEpochMillis,
                                if (groupStatus == SwarmGroupStatus.COMPLETED) "swarm_completed" else "swarm_failed",
                                "${oldGroup.name} Swarm ${if (groupStatus == SwarmGroupStatus.COMPLETED) "completed" else "failed"}"
                            )
                            oldGroup.copy(status = groupStatus, completedAt = event.atEpochMillis)
                        }
                    }
                }
            }
            SwarmLifecycleEventType.AGENT_TOOL_STARTED,
            SwarmLifecycleEventType.AGENT_TOOL_COMPLETED,
            SwarmLifecycleEventType.AGENT_TOOL_FAILED -> {
                val agent = agents.firstOrNull { it.id == event.agentId } ?: return snapshot
                if (agent.status != SwarmAgentStatus.RUNNING) return snapshot
                val toolLabel = event.toolName.ifBlank { "Oreshnik tool" }.take(100)
                val action = when (event.type) {
                    SwarmLifecycleEventType.AGENT_TOOL_STARTED -> "started"
                    SwarmLifecycleEventType.AGENT_TOOL_COMPLETED -> "completed"
                    else -> "failed"
                }
                newEvents += SwarmActivityEvent(
                    event.atEpochMillis,
                    when (event.type) {
                        SwarmLifecycleEventType.AGENT_TOOL_STARTED -> "agent_tool_started"
                        SwarmLifecycleEventType.AGENT_TOOL_COMPLETED -> "agent_tool_completed"
                        else -> "agent_tool_failed"
                    },
                    "${agent.swarmName} Swarm · ${agent.id} ${action} ${toolLabel}"
                )
            }
            SwarmLifecycleEventType.ORCHESTRATION_COMPLETED -> {
                if (agents.isNotEmpty()) {
                    val settledAgents = agents.map { agent ->
                        if (agent.status == SwarmAgentStatus.RECRUITED || agent.status == SwarmAgentStatus.RUNNING) {
                            agent.copy(
                                status = SwarmAgentStatus.FAILED,
                                completedAt = event.atEpochMillis,
                                completedElapsedRealtime = eventElapsedRealtime
                            )
                        } else agent
                    }
                    agents = settledAgents
                }
                groups = groups.map { group ->
                    if (group.status in setOf(SwarmGroupStatus.COMPLETED, SwarmGroupStatus.FAILED)) {
                        group
                    } else {
                        val members = agents.filter { it.swarmId == group.id }
                        if (members.all { it.status == SwarmAgentStatus.COMPLETED || it.status == SwarmAgentStatus.FAILED }) {
                            group.copy(
                                status = if (members.any { it.status == SwarmAgentStatus.COMPLETED }) SwarmGroupStatus.COMPLETED else SwarmGroupStatus.FAILED,
                                completedAt = event.atEpochMillis
                            )
                        } else group
                    }
                }
                completedAt = event.atEpochMillis
                completedElapsed = eventElapsedRealtime
                status = if (agents.any { it.status == SwarmAgentStatus.COMPLETED }) {
                    SwarmOrchestrationStatus.COMPLETED
                } else SwarmOrchestrationStatus.FAILED
                newEvents += SwarmActivityEvent(
                    event.atEpochMillis,
                    if (status == SwarmOrchestrationStatus.COMPLETED) "orchestration_completed" else "orchestration_failed",
                    if (status == SwarmOrchestrationStatus.COMPLETED) {
                        event.detail.ifBlank { "All delegated swarm tasks finished" }.take(180)
                    } else "Swarm orchestration finished without a successful subagent"
                )
            }
            SwarmLifecycleEventType.ORCHESTRATION_FAILED -> {
                agents = agents.map { agent ->
                    if (agent.status == SwarmAgentStatus.RECRUITED || agent.status == SwarmAgentStatus.RUNNING) {
                        agent.copy(
                            status = SwarmAgentStatus.FAILED,
                            completedAt = event.atEpochMillis,
                            completedElapsedRealtime = eventElapsedRealtime
                        )
                    } else agent
                }
                groups = groups.map { group ->
                    val members = agents.filter { it.swarmId == group.id }
                    if (group.status in setOf(SwarmGroupStatus.COMPLETED, SwarmGroupStatus.FAILED)) {
                        group
                    } else if (members.all { it.status == SwarmAgentStatus.COMPLETED || it.status == SwarmAgentStatus.FAILED }) {
                        group.copy(
                            status = if (members.any { it.status == SwarmAgentStatus.COMPLETED }) SwarmGroupStatus.COMPLETED else SwarmGroupStatus.FAILED,
                            completedAt = event.atEpochMillis
                        )
                    } else group
                }
                completedAt = event.atEpochMillis
                completedElapsed = eventElapsedRealtime
                status = SwarmOrchestrationStatus.FAILED
                newEvents += SwarmActivityEvent(
                    event.atEpochMillis,
                    "orchestration_failed",
                    event.detail.ifBlank { "Swarm orchestration failed before all tasks finished" }.take(180)
                )
            }
            SwarmLifecycleEventType.INITIALIZING -> Unit
        }

        return snapshot.copy(
            status = status,
            orchestrationStartedAt = startedAt,
            orchestrationStartedElapsedRealtime = startedElapsed,
            bootTimeEpochAtStart = bootEpoch,
            orchestrationCompletedAt = completedAt,
            orchestrationCompletedElapsedRealtime = completedElapsed,
            agents = agents,
            swarms = groups,
            liveActivityEvents = (snapshot.liveActivityEvents + newEvents).sortedBy { it.at }.takeLast(MAX_ACTIVITY_EVENTS)
        )
    }

    private val TERMINAL_STATUSES = setOf(SwarmOrchestrationStatus.COMPLETED, SwarmOrchestrationStatus.FAILED)
    private const val MAX_ACTIVITY_EVENTS = 100
}
