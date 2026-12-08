package com.cndrih.oreshnik.data

import android.content.Context
import androidx.room.withTransaction
import com.cndrih.oreshnik.AppFileLogger
import org.json.JSONArray
import org.json.JSONObject

/**
 * One-time, idempotent import of the old SharedPreferences JSON stores into Room.
 *
 * SharedPreferences are now a metadata-only compatibility cache. They must never replace
 * an existing Room session or delete normalized message rows during a later/retried import.
 */
internal fun shouldRestoreLegacySessionPayload(
    existingNormalizedMessageCount: Int,
    existingPayloadMessageCount: Int,
    incomingPayloadMessageCount: Int
): Boolean =
    existingNormalizedMessageCount == 0 &&
        existingPayloadMessageCount == 0 &&
        incomingPayloadMessageCount > 0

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

        var importedSessionCount = 0
        var preservedSessionCount = 0
        var importedTaskCount = 0
        database.withTransaction {
            val existingRows = dao.sessions().associateBy { it.id }
            val rowsToWrite = mutableListOf<ConversationSessionEntity>()
            importedSessions.distinctBy { it.id }.forEach { incoming ->
                val existing = existingRows[incoming.id]
                if (existing == null) {
                    rowsToWrite += incoming
                    importedSessionCount++
                } else {
                    val existingNormalizedCount = dao.messagesForSession(existing.id).size
                    val existingPayloadCount = payloadMessageCount(existing.payloadJson)
                    val incomingPayloadCount = payloadMessageCount(incoming.payloadJson)

                    // Replacing an existing parent row uses SQLite REPLACE semantics and can
                    // cascade-delete its normalized messages. Only restore a full legacy payload
                    // when the Room row and its child table are both genuinely empty.
                    if (shouldRestoreLegacySessionPayload(
                            existingNormalizedCount,
                            existingPayloadCount,
                            incomingPayloadCount
                        )
                    ) {
                        rowsToWrite += incoming
                        importedSessionCount++
                    } else {
                        preservedSessionCount++
                    }
                }
            }
            if (rowsToWrite.isNotEmpty()) dao.putSessions(rowsToWrite)

            // Do not overwrite newer task records with an older compatibility snapshot.
            val missingTasks = tasks.filter { dao.taskRun(it.id) == null }
            if (missingTasks.isNotEmpty()) {
                dao.putTasks(missingTasks)
                importedTaskCount = missingTasks.size
            }

            // Backfill only missing positions from a full legacy payload. Existing message rows
            // are authoritative and are never deleted as part of this migration.
            backfillMissingNormalizedMessages()
            dao.putMigrationState(MigrationStateEntity(MIGRATION_KEY, System.currentTimeMillis()))
        }

        statePrefs.edit().putBoolean("import_completed", true).apply()
        AppFileLogger.functionEvent(
            "StorageMigration",
            "importLegacyData",
            "SUCCESS",
            "importedSessions=$importedSessionCount preservedExistingSessions=$preservedSessionCount importedTasks=$importedTaskCount"
        )
        return MigrationReport(
            alreadyImported = false,
            sessions = importedSessionCount,
            taskRuns = importedTaskCount
        )
    }

    private fun payloadMessageCount(payloadJson: String): Int =
        runCatching {
            JSONObject(payloadJson).optJSONArray("messages")?.length() ?: 0
        }.getOrDefault(0)

    private suspend fun backfillMissingNormalizedMessages() {
        val dao = database.dataDao()
        val normalized = mutableListOf<ConversationMessageEntity>()
        dao.sessions().forEach { session ->
            val messages = JSONObject(session.payloadJson).optJSONArray("messages") ?: return@forEach
            val existingPositions = dao.messagesForSession(session.id).mapTo(hashSetOf()) { it.position }
            for (index in 0 until messages.length()) {
                if (index in existingPositions) continue
                val item = messages.optJSONObject(index)
                    ?: error("Legacy conversation ${session.id} contains an unreadable message at position $index")
                val role = item.optString("role", "user")
                require(role in setOf("user", "assistant", "system", "tool")) {
                    "Legacy conversation ${session.id} contains unsupported message role '$role' at position $index"
                }
                normalized += ConversationMessageEntity(
                    sessionId = session.id,
                    position = index,
                    role = role,
                    content = item.optString("content"),
                    createdAt = item.optLong("createdAt")
                )
            }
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
