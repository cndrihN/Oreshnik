package com.cndrih.oreshnik.data

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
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
    val events: List<TaskRunEvent> = emptyList()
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

    fun list(): List<TaskRun> = runCatching {
        val items = JSONArray(prefs.getString(KEY_RUNS, "[]"))
        (0 until items.length()).map { i ->
            val item = items.getJSONObject(i)
            TaskRun(
                id = item.getString("id"),
                prompt = item.optString("prompt"),
                agentName = item.optString("agentName"),
                model = item.optString("model"),
                status = item.optString("status", "unknown"),
                startedAt = item.optLong("startedAt"),
                finishedAt = item.optLong("finishedAt"),
                detail = item.optString("detail"),
                events = item.optJSONArray("events")?.let { eventArray ->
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
            )
        }.sortedByDescending { it.startedAt }
    }.onFailure { AppFileLogger.error("TaskRunStore", "Unable to parse local task history", it) }
        .getOrDefault(emptyList())

    suspend fun listFromRoom(): List<TaskRun> {
        val mirror = roomMirror ?: return list()
        val rows = mirror.loadTasks()
        if (rows.isEmpty()) return if (mirror.isLegacyImportComplete()) emptyList() else list()
        return rows.mapNotNull { row ->
            runCatching { parseTaskRun(JSONObject(row.payloadJson)) }
                .onFailure { AppFileLogger.warn("TaskRunStore", "Unable to parse Room task row id=${row.id.take(8)}", it) }
                .getOrNull()
        }.sortedByDescending { it.startedAt }
    }

    suspend fun startInRoom(prompt: String, agentName: String, model: String): String {
        val id = UUID.randomUUID().toString()
        val run = TaskRun(
            id = id,
            prompt = prompt.trim().take(500),
            agentName = agentName.take(80),
            model = model.take(160),
            status = "running",
            startedAt = System.currentTimeMillis()
        )
        persistRoom(listOf(run) + listFromRoom().take(49))
        return id
    }

    suspend fun recordEventInRoom(id: String, kind: String, label: String, detail: String = "") {
        require(kind in setOf("info", "model", "tool", "success", "warning", "error"))
        val event = TaskRunEvent(System.currentTimeMillis(), kind, label.take(120), detail.take(800))
        persistRoom(listFromRoom().map { run ->
            if (run.id == id) run.copy(events = (run.events + event).takeLast(100)) else run
        })
    }

    suspend fun finishInRoom(id: String, status: String, detail: String = "") {
        require(status in setOf("completed", "failed", "cancelled"))
        persistRoom(listFromRoom().map { run ->
            if (run.id == id) run.copy(status = status, finishedAt = System.currentTimeMillis(), detail = detail.take(500)) else run
        })
    }

    suspend fun recoverInterruptedInRoom() {
        val now = System.currentTimeMillis()
        persistRoom(listFromRoom().map { run ->
            if (run.status == "running") run.copy(
                status = "failed",
                finishedAt = now,
                detail = "App closed before this task completed."
            ) else run
        })
    }

    suspend fun clearFinishedInRoom() {
        val mirror = roomMirror
        if (mirror == null) clearFinished() else mirror.clearFinishedTasks()
    }

    private suspend fun persistRoom(runs: List<TaskRun>) {
        val mirror = roomMirror ?: run {
            persist(runs)
            return
        }
        mirror.replaceTasksAndWait(runs.take(50).map(::toEntity))
    }

    private fun toEntity(run: TaskRun): TaskRunEntity {
        val payload = JSONObject()
            .put("id", run.id)
            .put("prompt", run.prompt)
            .put("agentName", run.agentName)
            .put("model", run.model)
            .put("status", run.status)
            .put("startedAt", run.startedAt)
            .put("finishedAt", run.finishedAt)
            .put("detail", run.detail)
            .put("events", JSONArray().apply {
                run.events.takeLast(100).forEach { event ->
                    put(JSONObject().put("at", event.at).put("kind", event.kind)
                        .put("label", event.label).put("detail", event.detail))
                }
            })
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
            events = parsedEvents
        )
    }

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
        persist(listOf(run) + list().take(49))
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
        val array = JSONArray()
        val roomRows = mutableListOf<TaskRunEntity>()
        runs.take(50).forEach { run ->
            val payload = JSONObject()
                .put("id", run.id)
                .put("prompt", run.prompt)
                .put("agentName", run.agentName)
                .put("model", run.model)
                .put("status", run.status)
                .put("startedAt", run.startedAt)
                .put("finishedAt", run.finishedAt)
                .put("detail", run.detail)
                .put("events", JSONArray().apply {
                    run.events.takeLast(100).forEach { event ->
                        put(JSONObject()
                            .put("at", event.at)
                            .put("kind", event.kind)
                            .put("label", event.label)
                            .put("detail", event.detail))
                    }
                })
            array.put(payload)
            roomRows += TaskRunEntity(
                id = run.id,
                status = run.status,
                startedAt = run.startedAt,
                finishedAt = run.finishedAt,
                payloadJson = payload.toString()
            )
        }
        prefs.edit().putString(KEY_RUNS, array.toString()).apply()
        roomMirror?.replaceTasks(roomRows)
    }

    companion object {
        private const val KEY_RUNS = "runs_json"
    }
}
