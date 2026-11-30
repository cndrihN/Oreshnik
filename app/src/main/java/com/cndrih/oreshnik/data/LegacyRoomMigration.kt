package com.cndrih.oreshnik.data

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject

/**
 * One-time, idempotent import of the old SharedPreferences JSON stores into Room.
 * Source preferences are intentionally retained until a later release has verified
 * Room-backed reads/writes on real devices.
 */
class LegacyRoomMigration(context: Context, private val database: AgentDatabase) {
    private val appContext = context.applicationContext
    private val statePrefs = appContext.getSharedPreferences("agent_room_migration", Context.MODE_PRIVATE)

    suspend fun importLegacyData(): MigrationReport {
        val dao = database.dataDao()
        if (dao.migrationState(MIGRATION_KEY) != null) {
            return MigrationReport(alreadyImported = true, sessions = dao.sessionCount(), taskRuns = dao.taskRunCount())
        }

        val sessionsJson = appContext.getSharedPreferences("conversation_sessions_v1", Context.MODE_PRIVATE)
            .getString("sessions_json", "[]").orEmpty()
        val tasksJson = appContext.getSharedPreferences("agent_task_runs_v1", Context.MODE_PRIVATE)
            .getString("runs_json", "[]").orEmpty()
        val legacyMessages = appContext.getSharedPreferences("conversation_store", Context.MODE_PRIVATE)
            .getString("messages", "[]").orEmpty()

        val sessions = parseSessions(sessionsJson)
        val importedSessions = if (sessions.isNotEmpty()) sessions else legacyConversation(legacyMessages)
        val tasks = parseTasks(tasksJson)

        database.withTransaction {
            if (importedSessions.isNotEmpty()) dao.putSessions(importedSessions)
            if (tasks.isNotEmpty()) dao.putTasks(tasks)
            backfillNormalizedMessages()
            dao.putMigrationState(MigrationStateEntity(MIGRATION_KEY, System.currentTimeMillis()))
        }
        statePrefs.edit().putBoolean("import_completed", true).apply()
        return MigrationReport(alreadyImported = false, sessions = importedSessions.size, taskRuns = tasks.size)
    }

    private suspend fun backfillNormalizedMessages() {
        val dao = database.dataDao()
        dao.deleteAllMessages()
        val normalized = dao.sessions().flatMap { session ->
            runCatching {
                val messages = JSONObject(session.payloadJson).optJSONArray("messages") ?: JSONArray()
                (0 until messages.length()).mapNotNull { index ->
                    val item = messages.optJSONObject(index) ?: return@mapNotNull null
                    ConversationMessageEntity(
                        sessionId = session.id,
                        position = index,
                        role = item.optString("role", "user"),
                        content = item.optString("content"),
                        createdAt = item.optLong("createdAt")
                    )
                }
            }.getOrDefault(emptyList())
        }
        if (normalized.isNotEmpty()) dao.putMessages(normalized)
    }

    private fun parseSessions(raw: String): List<ConversationSessionEntity> {
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ConversationSessionEntity(
                id = id,
                title = item.optString("title", "New conversation"),
                agentId = item.optString("agentId"),
                createdAt = item.optLong("createdAt"),
                updatedAt = item.optLong("updatedAt"),
                payloadJson = item.toString()
            )
        }
    }

    private fun legacyConversation(raw: String): List<ConversationSessionEntity> {
        val messages = JSONArray(raw)
        if (messages.length() == 0) return emptyList()
        val now = System.currentTimeMillis()
        val payload = JSONObject()
            .put("id", "legacy-conversation")
            .put("title", "Imported conversation")
            .put("agentId", "")
            .put("messages", messages)
            .put("createdAt", now)
            .put("updatedAt", now)
        return listOf(ConversationSessionEntity("legacy-conversation", "Imported conversation", "", now, now, payload.toString()))
    }

    private fun parseTasks(raw: String): List<TaskRunEntity> {
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            TaskRunEntity(
                id = id,
                status = item.optString("status", "unknown"),
                startedAt = item.optLong("startedAt"),
                finishedAt = item.optLong("finishedAt"),
                payloadJson = item.toString()
            )
        }
    }

    companion object {
        private const val MIGRATION_KEY = "shared_preferences_json_v1"
    }
}

data class MigrationReport(
    val alreadyImported: Boolean,
    val sessions: Int,
    val taskRuns: Int
)
