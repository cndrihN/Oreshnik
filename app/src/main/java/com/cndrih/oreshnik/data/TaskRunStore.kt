package com.cndrih.oreshnik.data

import android.content.Context
import android.os.SystemClock
import com.cndrih.oreshnik.AppFileLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class TaskRun(
    val id: String,
    val prompt: String,
    val agentName: String,
    val model: String,
    val status: String,
    val startedAt: Long,
    val finishedAt: Long = 0L,
    val detail: String = "",
    val events: List<TaskRunEvent> = emptyList(),
    /** Conversation identity keeps orchestration cards attached to the correct transcript. */
    val conversationId: String = "",
    val placeholderTimestamp: Long = 0L,
    val swarmExecution: SwarmExecutionSnapshot? = null
)

data class TaskRunEvent(
    val at: Long,
    val kind: String,
    val label: String,
    val detail: String = ""
)

/** Small bounded, device-local execution journal. Stores task metadata, never API keys. */
class TaskRunStore(context: Context, private val roomMirror: RoomStoreMirror? = null) {
    private val prefs = context.getSharedPreferences("agent_task_runs_v1", Context.MODE_PRIVATE)
    private val appState = context.applicationContext as? com.cndrih.oreshnik.OreshnikApplication
    private val writeMutex = appState?.taskRunWriteMutex ?: Mutex()
    private val _localRuns = MutableStateFlow(readCachedRuns())
    /** Shared across TaskRunStore instances so a process-scoped child task can update a recreated Activity. */
    val runs: StateFlow<List<TaskRun>> = appState?.taskRuns ?: _localRuns.asStateFlow()

    init {
        appState?.publishTaskRuns(_localRuns.value)
    }

    fun list(): List<TaskRun> = runs.value

    private fun readCachedRuns(): List<TaskRun> = runCatching {
        val items = JSONArray(prefs.getString(KEY_RUNS, "[]"))
        (0 until items.length()).mapNotNull { i ->
            items.optJSONObject(i)?.let(::parseTaskRun)
        }.sortedByDescending { it.startedAt }
    }.onFailure { AppFileLogger.error("TaskRunStore", "Unable to parse local task history", it) }
        .getOrDefault(emptyList())

    suspend fun listFromRoom(): List<TaskRun> {
        val mirror = roomMirror ?: return list()
        val rows = mirror.loadTasks()
        if (rows.isEmpty()) {
            val cached = if (mirror.isLegacyImportComplete()) emptyList() else readCachedRuns()
            publish(cached)
            return cached
        }
        val result = rows.mapNotNull { row ->
            runCatching { parseTaskRun(JSONObject(row.payloadJson)) }
                .onFailure { AppFileLogger.warn("TaskRunStore", "Unable to parse Room task row id=${row.id.take(8)}", it) }
                .getOrNull()
        }.sortedByDescending { it.startedAt }
        publish(result)
        return result
    }

    suspend fun startInRoom(
        prompt: String,
        agentName: String,
        model: String,
        conversationId: String = "",
        placeholderTimestamp: Long = 0L
    ): String = writeMutex.withLock {
        val id = UUID.randomUUID().toString()
        val run = TaskRun(
            id = id,
            prompt = prompt.trim().take(500),
            agentName = agentName.take(80),
            model = model.take(160),
            status = "running",
            startedAt = System.currentTimeMillis(),
            conversationId = conversationId,
            placeholderTimestamp = placeholderTimestamp
        )
        persistRoom(listOf(run) + listFromRoom().filterNot { it.id == id }.take(49))
        id
    }

    suspend fun recordEventInRoom(id: String, kind: String, label: String, detail: String = "") = writeMutex.withLock {
        require(kind in setOf("info", "model", "tool", "success", "warning", "error"))
        val event = TaskRunEvent(System.currentTimeMillis(), kind, label.take(120), detail.take(800))
        persistRoom(listFromRoom().map { run ->
            if (run.id == id) run.copy(events = (run.events + event).takeLast(100)) else run
        })
    }

    /** Apply and persist an actual orchestrator event under a per-run identity. */
    suspend fun recordSwarmLifecycleEventInRoom(
        event: SwarmLifecycleEvent,
        eventElapsedRealtime: Long,
        bootTimeEpoch: Long
    ): SwarmExecutionSnapshot? = writeMutex.withLock {
        val parentTaskRunId = event.taskRunId.ifBlank { event.runId }
        var currentRuns = list()
        var run = currentRuns.firstOrNull { it.id == parentTaskRunId }
        if (run == null) {
            currentRuns = listFromRoom()
            run = currentRuns.firstOrNull { it.id == parentTaskRunId }
        }
        val targetRun = run ?: return@withLock null
        val next = SwarmExecutionReducer.reduce(
            current = targetRun.swarmExecution,
            conversationId = targetRun.conversationId,
            placeholderTimestamp = targetRun.placeholderTimestamp,
            event = event,
            eventElapsedRealtime = eventElapsedRealtime,
            bootTimeEpoch = bootTimeEpoch
        ) ?: return@withLock null
        if (next == targetRun.swarmExecution) return@withLock next
        val updatedRuns = currentRuns.map { item ->
            if (item.id == targetRun.id) item.copy(swarmExecution = next) else item
        }
        persistUpdatedRun(updatedRuns.first { it.id == targetRun.id }, updatedRuns)
        next
    }

    suspend fun finishInRoom(id: String, status: String, detail: String = "") = writeMutex.withLock {
        require(status in setOf("completed", "failed", "cancelled"))
        persistRoom(listFromRoom().map { run ->
            if (run.id == id && run.status == "running") {
                run.copy(status = status, finishedAt = System.currentTimeMillis(), detail = detail.take(500))
            } else run
        })
    }

    /**
     * Terminally fail one still-running task when the process-scoped agent coroutine escapes its
     * normal task boundary. A completed/cancelled task is never downgraded by this recovery path.
     */
    suspend fun failUnexpectedInRoom(id: String, detail: String): TaskRun? = writeMutex.withLock {
        val currentRuns = listFromRoom()
        val target = currentRuns.firstOrNull { it.id == id && it.status == "running" }
            ?: return@withLock null
        val now = System.currentTimeMillis()
        val safeDetail = detail.take(500)
        val event = TaskRunEvent(now, "error", "Unexpected agent failure", safeDetail.take(800))
        val failed = target.copy(
            status = "failed",
            finishedAt = now,
            detail = safeDetail,
            events = (target.events + event).takeLast(100)
        )
        persistRoom(currentRuns.map { run -> if (run.id == id) failed else run })
        failed
    }

    /**
     * Mark only orphaned runs as interrupted. Active placeholders are supplied by the process task
     * registry so Activity recreation cannot accidentally terminate a task in another conversation.
     */
    suspend fun recoverInterruptedInRoom(activePlaceholders: Set<Long> = emptySet()): List<TaskRun> =
        writeMutex.withLock {
            val now = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val bootEpoch = now - elapsed
            val existing = listFromRoom()
            val recovered = existing.map { run ->
                if (run.status != "running" || run.placeholderTimestamp in activePlaceholders) run else {
                    val recoveredSwarm = run.swarmExecution?.let { snapshot ->
                        SwarmExecutionReducer.reduce(
                            current = snapshot,
                            conversationId = run.conversationId,
                            placeholderTimestamp = run.placeholderTimestamp,
                            event = SwarmLifecycleEvent(
                                runId = snapshot.runId,
                                type = SwarmLifecycleEventType.ORCHESTRATION_FAILED,
                                atEpochMillis = now,
                                detail = "Execution was interrupted when Oreshnik closed.",
                                taskRunId = run.id
                            ),
                            eventElapsedRealtime = elapsed,
                            bootTimeEpoch = bootEpoch
                        )
                    }
                    run.copy(
                        status = "interrupted",
                        finishedAt = now,
                        detail = "The app process stopped before this task completed. The saved conversation is available to continue.",
                        events = (run.events + TaskRunEvent(
                            now, "warning", "Task interrupted",
                            "The process ended before the model completed. Completed tool actions were not replayed."
                        )).takeLast(100),
                        swarmExecution = recoveredSwarm
                    )
                }
            }
            val interruptedIds = recovered.filter { it.status == "interrupted" && existing.any { old ->
                old.id == it.id && old.status == "running"
            } }.map { it.id }.toSet()
            persistRoom(recovered)
            recovered.filter { it.id in interruptedIds }
        }

    suspend fun clearFinishedInRoom() = writeMutex.withLock {
        val mirror = roomMirror
        if (mirror == null) {
            persist(list().filter { it.status == "running" })
        } else {
            mirror.clearFinishedTasks()
            listFromRoom()
        }
    }

    /** Persist high-frequency swarm events with a single-row Room upsert, not a history-table rewrite. */
    private suspend fun persistUpdatedRun(updatedRun: TaskRun, allRuns: List<TaskRun>) {
        val bounded = allRuns.sortedByDescending { it.startedAt }.take(MAX_RUNS)
        val mirror = roomMirror
        if (mirror == null) {
            persist(bounded)
            return
        }
        mirror.updateTask(toEntity(updatedRun))
        cache(bounded)
    }

    private suspend fun persistRoom(runs: List<TaskRun>) {
        val bounded = runs.sortedByDescending { it.startedAt }.take(MAX_RUNS)
        val mirror = roomMirror
        if (mirror == null) {
            persist(bounded)
            return
        }
        mirror.replaceTasksAndWait(bounded.map(::toEntity))
        cache(bounded)
    }

    private fun toEntity(run: TaskRun): TaskRunEntity {
        val payload = encodeTaskRun(run)
        return TaskRunEntity(run.id, run.status, run.startedAt, run.finishedAt, payload.toString())
    }

    private fun parseTaskRun(item: JSONObject): TaskRun {
        val parsedEvents = item.optJSONArray("events")?.let { eventArray ->
            (0 until eventArray.length()).mapNotNull { index ->
                eventArray.optJSONObject(index)?.let { event ->
                    TaskRunEvent(
                        at = event.optLong("at"),
                        kind = event.optString("kind", "info"),
                        label = event.optString("label"),
                        detail = event.optString("detail")
                    )
                }
            }
        }.orEmpty()
        return TaskRun(
            id = item.getString("id"),
            prompt = item.optString("prompt"),
            agentName = item.optString("agentName"),
            model = item.optString("model"),
            status = item.optString("status", "unknown"),
            startedAt = item.optLong("startedAt"),
            finishedAt = item.optLong("finishedAt"),
            detail = item.optString("detail"),
            events = parsedEvents,
            conversationId = item.optString("conversationId"),
            placeholderTimestamp = item.optLong("placeholderTimestamp"),
            swarmExecution = item.optJSONObject("swarmExecution")?.let(::parseSwarmExecution)
        )
    }

    private fun encodeTaskRun(run: TaskRun): JSONObject =
        JSONObject()
            .put("id", run.id)
            .put("prompt", run.prompt)
            .put("agentName", run.agentName)
            .put("model", run.model)
            .put("status", run.status)
            .put("startedAt", run.startedAt)
            .put("finishedAt", run.finishedAt)
            .put("detail", run.detail)
            .put("conversationId", run.conversationId)
            .put("placeholderTimestamp", run.placeholderTimestamp)
            .put("events", JSONArray().apply {
                run.events.takeLast(100).forEach { event ->
                    put(JSONObject().put("at", event.at).put("kind", event.kind)
                        .put("label", event.label).put("detail", event.detail))
                }
            }).apply {
                run.swarmExecution?.let { put("swarmExecution", encodeSwarmExecution(it)) }
            }

    private fun encodeSwarmExecution(snapshot: SwarmExecutionSnapshot) = JSONObject()
        .put("runId", snapshot.runId)
        .put("conversationId", snapshot.conversationId)
        .put("placeholderTimestamp", snapshot.placeholderTimestamp)
        .put("status", snapshot.status.name)
        .put("orchestrationStartedAt", snapshot.orchestrationStartedAt ?: JSONObject.NULL)
        .put("orchestrationStartedElapsedRealtime", snapshot.orchestrationStartedElapsedRealtime ?: JSONObject.NULL)
        .put("bootTimeEpochAtStart", snapshot.bootTimeEpochAtStart ?: JSONObject.NULL)
        .put("orchestrationCompletedAt", snapshot.orchestrationCompletedAt ?: JSONObject.NULL)
        .put("orchestrationCompletedElapsedRealtime", snapshot.orchestrationCompletedElapsedRealtime ?: JSONObject.NULL)
        .put("maxParallelism", snapshot.maxParallelism)
        .put("agents", JSONArray().apply {
            snapshot.agents.forEach { agent ->
                put(JSONObject()
                    .put("id", agent.id)
                    .put("specialty", agent.specialty)
                    .put("swarmId", agent.swarmId)
                    .put("swarmName", agent.swarmName)
                    .put("status", agent.status.name)
                    .put("startedAt", agent.startedAt ?: JSONObject.NULL)
                    .put("startedElapsedRealtime", agent.startedElapsedRealtime ?: JSONObject.NULL)
                    .put("completedAt", agent.completedAt ?: JSONObject.NULL)
                    .put("completedElapsedRealtime", agent.completedElapsedRealtime ?: JSONObject.NULL))
            }
        })
        .put("swarms", JSONArray().apply {
            snapshot.swarms.forEach { swarm ->
                put(JSONObject()
                    .put("id", swarm.id)
                    .put("name", swarm.name)
                    .put("agentIds", JSONArray(swarm.agentIds))
                    .put("status", swarm.status.name)
                    .put("startedAt", swarm.startedAt ?: JSONObject.NULL)
                    .put("completedAt", swarm.completedAt ?: JSONObject.NULL))
            }
        })
        .put("liveActivityEvents", JSONArray().apply {
            snapshot.liveActivityEvents.takeLast(100).forEach { event ->
                put(JSONObject().put("at", event.at).put("kind", event.kind).put("message", event.message))
            }
        })

    private fun parseSwarmExecution(item: JSONObject): SwarmExecutionSnapshot {
        val agents = item.optJSONArray("agents")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { agent ->
                    SwarmAgentExecution(
                        id = agent.optString("id"),
                        specialty = agent.optString("specialty"),
                        swarmId = agent.optString("swarmId"),
                        swarmName = agent.optString("swarmName"),
                        status = runCatching { SwarmAgentStatus.valueOf(agent.optString("status")) }
                            .getOrDefault(SwarmAgentStatus.RECRUITED),
                        startedAt = agent.optLongOrNull("startedAt"),
                        startedElapsedRealtime = agent.optLongOrNull("startedElapsedRealtime"),
                        completedAt = agent.optLongOrNull("completedAt"),
                        completedElapsedRealtime = agent.optLongOrNull("completedElapsedRealtime")
                    )
                }
            }
        }.orEmpty()
        val swarms = item.optJSONArray("swarms")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { swarm ->
                    val ids = swarm.optJSONArray("agentIds")?.let { idsArray ->
                        (0 until idsArray.length()).map { idsArray.optString(it) }
                    }.orEmpty()
                    SwarmGroupExecution(
                        id = swarm.optString("id"),
                        name = swarm.optString("name"),
                        agentIds = ids,
                        status = runCatching { SwarmGroupStatus.valueOf(swarm.optString("status")) }
                            .getOrDefault(SwarmGroupStatus.WAITING),
                        startedAt = swarm.optLongOrNull("startedAt"),
                        completedAt = swarm.optLongOrNull("completedAt")
                    )
                }
            }
        }.orEmpty()
        val activity = item.optJSONArray("liveActivityEvents")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { event ->
                    SwarmActivityEvent(event.optLong("at"), event.optString("kind"), event.optString("message"))
                }
            }
        }.orEmpty()
        return SwarmExecutionSnapshot(
            runId = item.optString("runId"),
            conversationId = item.optString("conversationId"),
            placeholderTimestamp = item.optLong("placeholderTimestamp"),
            status = runCatching { SwarmOrchestrationStatus.valueOf(item.optString("status")) }
                .getOrDefault(SwarmOrchestrationStatus.IDLE),
            orchestrationStartedAt = item.optLongOrNull("orchestrationStartedAt"),
            orchestrationStartedElapsedRealtime = item.optLongOrNull("orchestrationStartedElapsedRealtime"),
            bootTimeEpochAtStart = item.optLongOrNull("bootTimeEpochAtStart"),
            orchestrationCompletedAt = item.optLongOrNull("orchestrationCompletedAt"),
            orchestrationCompletedElapsedRealtime = item.optLongOrNull("orchestrationCompletedElapsedRealtime"),
            maxParallelism = item.optInt("maxParallelism", 1).coerceAtLeast(1),
            agents = agents,
            swarms = swarms,
            liveActivityEvents = activity
        )
    }

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

    fun start(prompt: String, agentName: String, model: String): String {
        val id = UUID.randomUUID().toString()
        val run = TaskRun(
            id = id,
            prompt = prompt.trim().take(500),
            agentName = agentName.take(80),
            model = model.take(160),
            status = "running",
            startedAt = System.currentTimeMillis()
        )
        persist(listOf(run) + list().take(MAX_RUNS - 1))
        return id
    }

    fun finish(id: String, status: String, detail: String = "") {
        require(status in setOf("completed", "failed", "cancelled"))
        persist(list().map { run ->
            if (run.id == id) run.copy(
                status = status,
                finishedAt = System.currentTimeMillis(),
                detail = detail.take(500)
            ) else run
        })
    }

    fun recordEvent(id: String, kind: String, label: String, detail: String = "") {
        require(kind in setOf("info", "model", "tool", "success", "warning", "error"))
        val cleanEvent = TaskRunEvent(
            at = System.currentTimeMillis(),
            kind = kind,
            label = label.take(120),
            detail = detail.take(800)
        )
        persist(list().map { run ->
            if (run.id == id) run.copy(events = (run.events + cleanEvent).takeLast(100)) else run
        })
    }

    /** Mark orphaned runs after process death so the activity log never leaves stale Running entries. */
    fun recoverInterrupted() {
        val now = System.currentTimeMillis()
        persist(list().map { run ->
            if (run.status == "running") run.copy(
                status = "failed",
                finishedAt = now,
                detail = "App closed before this task completed."
            ) else run
        })
    }

    fun clearFinished() {
        persist(list().filter { it.status == "running" })
    }

    private fun persist(runs: List<TaskRun>) {
        cache(runs)
        roomMirror?.replaceTasks(runs.take(MAX_RUNS).map(::toEntity))
    }

    private fun cache(runs: List<TaskRun>) {
        val bounded = runs.sortedByDescending { it.startedAt }.take(MAX_RUNS)
        val array = JSONArray()
        bounded.forEach { array.put(encodeTaskRun(it)) }
        prefs.edit().putString(KEY_RUNS, array.toString()).apply()
        publish(bounded)
    }

    private fun publish(snapshot: List<TaskRun>) {
        val bounded = snapshot.sortedByDescending { it.startedAt }.take(MAX_RUNS)
        _localRuns.value = bounded
        appState?.publishTaskRuns(bounded)
    }

    companion object {
        private const val KEY_RUNS = "runs_json"
        private const val MAX_RUNS = 50
    }
}
