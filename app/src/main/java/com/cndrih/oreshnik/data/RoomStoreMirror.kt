package com.cndrih.oreshnik.data

import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

internal fun hasCompleteNormalizedMessagePositions(
    positions: List<Int>,
    expectedCount: Int? = null
): Boolean {
    if (positions.any { it < 0 }) return false
    val sorted = positions.sorted()
    if (sorted.distinct().size != sorted.size) return false
    val requiredCount = expectedCount ?: ((sorted.lastOrNull() ?: -1) + 1)
    return sorted == (0 until requiredCount).toList()
}

/**
 * Asynchronous Room mirror used while the UI-facing stores retain their synchronous API.
 * SharedPreferences remain the immediate-read cache during this transition; every mutation
 * is also persisted transactionally in Room on Dispatchers.IO.
 */
class RoomStoreMirror(private val database: AgentDatabase) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val enqueueLock = Any()
    private var pendingWrite: Job? = null

    private suspend fun awaitWrites() {
        val pending = synchronized(enqueueLock) { pendingWrite }
        pending?.join()
    }

    suspend fun flush() { awaitWrites() }

    suspend fun loadSessions(): List<ConversationSessionEntity> {
        awaitWrites()
        return database.dataDao().sessions()
    }

    suspend fun loadMessages(sessionId: String): List<ConversationMessageEntity> {
        awaitWrites()
        return database.dataDao().messagesForSession(sessionId)
    }

    suspend fun loadMessagesForSessions(sessionIds: List<String>): List<ConversationMessageEntity> {
        if (sessionIds.isEmpty()) return emptyList()
        awaitWrites()
        return database.dataDao().messagesForSessions(sessionIds)
    }

    suspend fun loadTasks(): List<TaskRunEntity> {
        awaitWrites()
        return database.dataDao().taskRuns(50)
    }

    suspend fun isLegacyImportComplete(): Boolean = database.dataDao().hasLegacyImport()

    private fun enqueueWrite(block: suspend () -> Unit) {
        synchronized(enqueueLock) {
            val previous = pendingWrite
            pendingWrite = scope.launch {
                runCatching { previous?.join() }
                    .onFailure { Log.e("AI-CN-Storage", "Previous Room write failed; continuing with the newest snapshot", it) }
                runCatching { block() }
                    .onFailure { Log.e("AI-CN-Storage", "Room snapshot write failed", it) }
            }
        }
    }

    /**
     * Extract normalized messages strictly. Silently skipping a malformed row here would make
     * the next replace-all transaction permanently erase that message from Room.
     */
    private suspend fun putNormalizedMessages(items: List<ConversationSessionEntity>) {
        val messages = items.flatMap { session ->
            val array = JSONObject(session.payloadJson).optJSONArray("messages") ?: JSONArray()
            (0 until array.length()).map { index ->
                val message = array.optJSONObject(index)
                    ?: error("Conversation ${session.id} contains an unreadable message at position $index")
                val role = message.optString("role")
                require(role in setOf("user", "assistant", "system", "tool")) {
                    "Conversation ${session.id} has an unsupported message role '$role' at position $index"
                }
                ConversationMessageEntity(
                    sessionId = session.id,
                    position = index,
                    role = role,
                    content = message.optString("content"),
                    createdAt = message.optLong("createdAt")
                )
            }
        }
        if (messages.isNotEmpty()) database.dataDao().putMessages(messages)
    }

    private fun metadataOnly(items: List<ConversationSessionEntity>): List<ConversationSessionEntity> =
        items.map { item ->
            val payload = JSONObject(item.payloadJson).apply {
                // Keep the expected normalized message count, including zero, after removing
                // the compatibility array. This lets an untouched empty session be verified
                // on later compaction passes instead of blocking every subsequent pass.
                optJSONArray("messages")?.let { put("_normalizedMessageCount", it.length()) }
                remove("messages")
            }
            item.copy(payloadJson = payload.toString())
        }

    /** Fail the surrounding Room transaction if normalized message rows were not fully written. */
    private suspend fun verifyNormalizedMessages(items: List<ConversationSessionEntity>) {
        val dao = database.dataDao()
        items.forEach { session ->
            val expectedCount = JSONObject(session.payloadJson)
                .optJSONArray("messages")?.length() ?: 0
            val actual = dao.messagesForSession(session.id)
            val expectedPositions = (0 until expectedCount).toList()
            val actualPositions = actual.map { it.position }.sorted()
            check(actual.size == expectedCount && actualPositions == expectedPositions) {
                "Conversation ${session.id} message write verification failed: expected=$expectedCount actual=${actual.size}"
            }
        }
    }

    suspend fun replaceSessionsAndWait(items: List<ConversationSessionEntity>) {
        awaitWrites()
        database.withTransaction {
            val dao = database.dataDao()
            // Clear normalized children explicitly; don't rely solely on FK cascade on upgraded DBs.
            dao.deleteAllMessages()
            dao.deleteAllSessions()
            if (items.isNotEmpty()) {
                dao.putSessions(metadataOnly(items))
                putNormalizedMessages(items)
                verifyNormalizedMessages(items)
            }
        }
    }

    fun replaceSessions(items: List<ConversationSessionEntity>) {
        enqueueWrite {
            database.withTransaction {
                val dao = database.dataDao()
                // Clear normalized children explicitly; don't rely solely on FK cascade on upgraded DBs.
                dao.deleteAllMessages()
                dao.deleteAllSessions()
                if (items.isNotEmpty()) {
                    dao.putSessions(metadataOnly(items))
                    putNormalizedMessages(items)
                    verifyNormalizedMessages(items)
                }
            }
        }
    } 

    /** Replace only one session and its child message rows; unrelated conversations are untouched. */
    /**
     * Remove legacy message arrays from Room session payloads only when normalized rows already
     * contain every message. If any session is incomplete or malformed, preserve all payloads.
     */
    suspend fun compactSessionPayloadsAndWait(): Boolean {
        awaitWrites()
        return database.withTransaction {
            val dao = database.dataDao()
            val sessions = dao.sessions()
            val normalizedPositions = dao.allMessages()
                .groupBy { it.sessionId }
                .mapValues { (_, messages) -> messages.map { it.position } }
            val complete = runCatching {
                sessions.all { session ->
                    val messages = JSONObject(session.payloadJson).optJSONArray("messages")
                    val positions = normalizedPositions[session.id].orEmpty()
                    if (messages == null) {
                        val payload = JSONObject(session.payloadJson)
                        val expectedCount = payload.optInt("_normalizedMessageCount", -1)
                        when {
                            expectedCount >= 0 ->
                                hasCompleteNormalizedMessagePositions(positions, expectedCount)
                            positions.isNotEmpty() ->
                                hasCompleteNormalizedMessagePositions(positions)
                            // Legacy metadata-only empty conversations have no count marker.
                            // Their untouched default title is the only safe indication that
                            // they were intentionally empty rather than truncated.
                            session.title == "New conversation" -> true
                            else -> false
                        }
                    } else {
                        hasCompleteNormalizedMessagePositions(positions, messages.length())
                    }
                }
            }.getOrDefault(false)
            if (!complete) return@withTransaction false

            // Do not use INSERT OR REPLACE for a parent conversation row here. SQLite implements
            // REPLACE as DELETE + INSERT, which triggers ON DELETE CASCADE and destroys the
            // normalized conversation_messages rows we just verified. Update only the payload.
            sessions.forEach { session ->
                val compactedPayload = JSONObject(session.payloadJson).apply { remove("messages") }.toString()
                check(dao.updateSessionPayload(session.id, compactedPayload) == 1) {
                    "Conversation metadata disappeared while compacting session ${session.id}."
                }
            }
            true
        }
    }

    suspend fun upsertSessionAndWait(item: ConversationSessionEntity) {
        awaitWrites()
        database.withTransaction {
            val dao = database.dataDao()
            dao.putSessions(metadataOnly(listOf(item)))
            dao.deleteMessagesForSession(item.id)
            putNormalizedMessages(listOf(item))
            verifyNormalizedMessages(listOf(item))
        }
    }

    fun upsertSession(item: ConversationSessionEntity) {
        enqueueWrite {
            database.withTransaction {
                val dao = database.dataDao()
                dao.putSessions(metadataOnly(listOf(item)))
                dao.deleteMessagesForSession(item.id)
                putNormalizedMessages(listOf(item))
                verifyNormalizedMessages(listOf(item))
            }
        }
    }

    suspend fun updateTask(item: TaskRunEntity) {
        awaitWrites()
        database.dataDao().putTasks(listOf(item))
    }

    suspend fun clearFinishedTasks() {
        awaitWrites()
        database.dataDao().deleteFinishedTaskRuns()
    }

    suspend fun replaceTasksAndWait(items: List<TaskRunEntity>) {
        awaitWrites()
        database.withTransaction {
            val dao = database.dataDao()
            dao.deleteAllTasks()
            if (items.isNotEmpty()) dao.putTasks(items)
        }
    }

    fun replaceTasks(items: List<TaskRunEntity>) {
        enqueueWrite {
            database.withTransaction {
                val dao = database.dataDao()
                dao.deleteAllTasks()
                if (items.isNotEmpty()) dao.putTasks(items)
            }
        }
    }
}
