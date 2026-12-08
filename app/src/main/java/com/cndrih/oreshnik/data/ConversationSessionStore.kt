package com.cndrih.oreshnik.data

import android.content.Context
import android.util.Log
import com.cndrih.oreshnik.AppFileLogger
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Remove duplicate assistant bubbles from legacy/concurrently-written histories.
 * Only adjacent, byte-identical, non-empty assistant turns are collapsed; user turns and
 * distinct assistant replies are never changed.
 */
internal fun normalizeConversationHistory(messages: List<ChatMessage>): List<ChatMessage> {
    val normalized = ArrayList<ChatMessage>(messages.size)
    messages.forEach { message ->
        val previous = normalized.lastOrNull()
        val duplicateAssistant = message.role == "assistant" &&
            !message.isTransientNotice &&
            message.content.isNotBlank() &&
            previous?.role == "assistant" &&
            previous.createdAt == message.createdAt &&
            !previous.isTransientNotice &&
            previous.content == message.content
        if (!duplicateAssistant) normalized += message
    }
    return normalized
}

/** Merge append-only snapshots by stable message identity so concurrent task/UI saves do not erase turns. */
internal fun mergeConversationMessages(
    current: List<ChatMessage>,
    incoming: List<ChatMessage>
): List<ChatMessage> {
    data class Identity(val createdAt: Long, val role: String, val occurrence: Int)
    fun identify(items: List<ChatMessage>): List<Pair<Identity, ChatMessage>> {
        val counts = HashMap<Pair<Long, String>, Int>()
        return items.map { message ->
            val base = message.createdAt to message.role
            val occurrence = counts.getOrDefault(base, 0)
            counts[base] = occurrence + 1
            Identity(message.createdAt, message.role, occurrence) to message
        }
    }
    val merged = LinkedHashMap<Identity, ChatMessage>()
    identify(current).forEach { (key, message) -> merged[key] = message }
    identify(incoming).forEach { (key, message) ->
        val existing = merged[key]
        // A task snapshot may have been captured while an older assistant reply was still shown
        // as an empty live placeholder. Never let that stale blank overwrite the completed reply
        // already stored for the same message identity in Room.
        val staleBlankAssistantPlaceholder = message.role == "assistant" &&
            message.content.isBlank() &&
            existing?.role == "assistant" &&
            existing.content.isNotBlank()
        if (!staleBlankAssistantPlaceholder) merged[key] = message
    }
    return merged.entries.sortedBy { it.key.createdAt }.map { it.value }
}

/** Device-local conversation history with one independently persisted message list per session. */
class ConversationSessionStore(context: Context, private val roomMirror: RoomStoreMirror? = null) {
    private val prefs = context.getSharedPreferences("conversation_sessions_v1", Context.MODE_PRIVATE)
    private val mutationMutex = Mutex()
    private val malformedPreferenceEntries = mutableListOf<Any>()
    @Volatile private var unreadablePreferenceRoot: String? = null

    @Synchronized
    fun list(): List<ConversationSession> {
        val raw = prefs.getString(KEY_SESSIONS, "[]") ?: "[]"
        val array = try {
            JSONArray(raw)
        } catch (error: Exception) {
            unreadablePreferenceRoot = raw
            if (!prefs.contains(KEY_SESSIONS_CORRUPT_BACKUP)) {
                prefs.edit().putString(KEY_SESSIONS_CORRUPT_BACKUP, raw).commit()
            }
            Log.e("ConversationStore", "Session preferences are unreadable; preserving the original payload and refusing writes.", error)
            malformedPreferenceEntries.clear()
            return emptyList()
        }

        unreadablePreferenceRoot = null
        malformedPreferenceEntries.clear()
        val sessions = ArrayList<ConversationSession>(array.length())
        for (index in 0 until array.length()) {
            val item = array.opt(index)
            val objectRow = item as? JSONObject
            if (objectRow == null) {
                malformedPreferenceEntries += item ?: JSONObject.NULL
                continue
            }
            val parsed = runCatching { parseSession(objectRow) }.getOrNull()
            if (parsed == null) {
                // Keep malformed rows byte-for-byte as JSON values when a later valid row is saved.
                malformedPreferenceEntries += JSONObject(objectRow.toString())
            } else {
                sessions += parsed
            }
        }
        return sessions.sortedByDescending { it.updatedAt }
    }

    suspend fun listFromRoom(): List<ConversationSession> {
        val mirror = roomMirror ?: return list()
        val rows = mirror.loadSessions()
        if (rows.isEmpty()) return if (mirror.isLegacyImportComplete()) emptyList() else list()
        val messagesBySession = mirror.loadMessagesForSessions(rows.map { it.id }).groupBy { it.sessionId }
        return rows.map { row ->
            val normalized = messagesBySession[row.id].orEmpty()
                .distinctBy { it.position }
                .map { ChatMessage(it.role, it.content, it.createdAt) }
            runCatching { parseSession(JSONObject(row.payloadJson), normalized) }.getOrElse { error ->
                // A damaged compatibility payload must not cause a healthy Room session row and
                // its normalized messages to disappear from the next snapshot replacement.
                Log.e("ConversationStore", "Recovering session ${row.id} from Room columns and normalized messages.", error)
                ConversationSession(
                    id = row.id,
                    title = row.title,
                    agentId = row.agentId,
                    messages = normalizeConversationHistory(normalized),
                    createdAt = row.createdAt,
                    updatedAt = row.updatedAt
                )
            }
        }.sortedByDescending { it.updatedAt }
    }

    suspend fun findFromRoom(id: String): ConversationSession? {
        val mirror = roomMirror ?: return list().firstOrNull { it.id == id }
        val row = mirror.loadSessions().firstOrNull { it.id == id }
            ?: return if (mirror.isLegacyImportComplete()) null else list().firstOrNull { it.id == id }
        val normalized = mirror.loadMessages(id)
            .distinctBy { it.position }
            .map { ChatMessage(it.role, it.content, it.createdAt) }
        return runCatching { parseSession(JSONObject(row.payloadJson), normalized) }.getOrElse { error ->
            Log.e("ConversationStore", "Recovering session ${row.id} from Room columns and normalized messages.", error)
            ConversationSession(
                id = row.id,
                title = row.title,
                agentId = row.agentId,
                messages = normalizeConversationHistory(normalized),
                createdAt = row.createdAt,
                updatedAt = row.updatedAt
            )
        }
    }

    private fun parseSession(item: JSONObject, normalizedMessages: List<ChatMessage>? = null): ConversationSession {
        val id = item.optString("id").takeIf { it.isNotBlank() }
            ?: error("Conversation row has no id")
        val messagesJson = item.optJSONArray("messages") ?: JSONArray()
        val roomMessages = normalizedMessages?.takeIf { it.isNotEmpty() }
        val parsedMessages = if (roomMessages != null) {
            roomMessages.mapIndexed { messageIndex, message ->
                if (message.createdAt > 0L) message
                else message.copy(createdAt = legacyMessageTimestamp(id, messageIndex))
            }
        } else {
            (0 until messagesJson.length()).map { messageIndex ->
                // Treat an unreadable child as an unreadable session row. The raw session JSON is
                // preserved by list() instead of silently dropping the message on the next save.
                val message = messagesJson.optJSONObject(messageIndex)
                    ?: error("Conversation $id contains an unreadable message at position $messageIndex")
                val timestamp = message.optLong("createdAt", legacyMessageTimestamp(id, messageIndex))
                ChatMessage(
                    role = message.getString("role"),
                    content = message.getString("content"),
                    createdAt = if (timestamp > 0L) timestamp else legacyMessageTimestamp(id, messageIndex)
                )
            }
        }
        return ConversationSession(
            id = id,
            title = item.optString("title", "New conversation"),
            agentId = item.optString("agentId"),
            messages = normalizeConversationHistory(parsedMessages),
            createdAt = item.optLong("createdAt", legacySessionTimestamp(id)),
            updatedAt = item.optLong("updatedAt", legacySessionTimestamp(id))
        )
    }

    private fun legacyMessageTimestamp(sessionId: String, messageIndex: Int): Long =
        LEGACY_TIMESTAMP_BASE + ((sessionId.hashCode().toLong() and 0x7fffffffL) * LEGACY_TIMESTAMP_STRIDE) + messageIndex

    private fun normalizeLegacyTimestamps(sessionId: String, messages: List<ChatMessage>): List<ChatMessage> =
        messages.mapIndexed { index, message ->
            if (message.createdAt > 0L) message
            else message.copy(createdAt = legacyMessageTimestamp(sessionId, index))
        }

    private fun legacySessionTimestamp(sessionId: String): Long =
        LEGACY_TIMESTAMP_BASE + ((sessionId.hashCode().toLong() and 0x7fffffffL) * LEGACY_TIMESTAMP_STRIDE)

    suspend fun ensureInitializedInRoom(defaultAgentId: String, legacyMessages: List<ChatMessage>) =
        mutationMutex.withLock {
            val existing = listFromRoom()
            if (existing.isNotEmpty()) {
                // Idempotent migration: Room payload arrays are removed only after all their
                // messages have been confirmed in the normalized conversation_messages table.
                roomMirror?.compactSessionPayloadsAndWait()
                if (activeId() !in existing.map { it.id }) persistActiveId(existing.first().id)
                return@withLock
            }
            val initialId = UUID.randomUUID().toString()
            require(legacyMessages.size <= MAX_MESSAGES) { "Conversation exceeds the $MAX_MESSAGES-message migration limit" }
            val initial = ConversationSession(
                id = initialId,
                title = legacyMessages.firstOrNull { it.role == "user" }?.content?.take(48) ?: "New conversation",
                agentId = defaultAgentId,
                messages = normalizeLegacyTimestamps(initialId, legacyMessages)
            )
            persistRoom(listOf(initial), changedSession = initial)
            persistActiveId(initial.id)
        }

    suspend fun activeFromRoom(): ConversationSession? {
        val items = listFromRoom()
        val storedId = activeId()
        val selected = items.firstOrNull { it.id == storedId } ?: items.firstOrNull()
        // Recover a stale/missing preference pointer from the authoritative Room rows.
        // This keeps the same chat (and its Project association) selected after process death.
        if (selected?.id != storedId) persistActiveId(selected?.id)
        return selected
    }

    suspend fun createInRoom(agentId: String): ConversationSession = mutationMutex.withLock {
        val created = ConversationSession(UUID.randomUUID().toString(), "New conversation", agentId)
        persistRoom(listFromRoom() + created, changedSession = created)
        persistActiveId(created.id)

        // A session is not ready for composer input until both the Room row and active pointer
        // have been read back successfully. This makes failure visible at the point of creation.
        val stored = findFromRoom(created.id)
        check(stored != null && stored.id == activeId()) {
            "New conversation could not be confirmed in durable storage."
        }
        AppFileLogger.functionEvent(
            "ConversationStore",
            "createInRoom",
            "VERIFIED",
            "session=${created.id.take(8)} active=true"
        )
        created
    }

    /**
     * Load and activate a session as one serialized operation. The optional request guard is
     * checked after Room returns but before the durable active-session pointer is changed, so
     * a slower, older drawer tap cannot reactivate the wrong conversation.
     */
    suspend fun activateFromRoom(
        id: String,
        isRequestCurrent: () -> Boolean = { true }
    ): ConversationSession = mutationMutex.withLock {
        val session = findFromRoom(id) ?: error("Conversation not found")
        if (!isRequestCurrent()) {
            throw CancellationException("Conversation selection was superseded by a newer request.")
        }
        persistActiveId(id)
        session
    }

    /** Save a task's captured conversation without changing whichever session is currently open. */
    suspend fun saveInRoom(id: String, messages: List<ChatMessage>, agentId: String): Boolean =
        mutationMutex.withLock {
            val items = listFromRoom()
            val current = items.firstOrNull { it.id == id }
            if (current == null) {
                // A process-scoped task can outlive the Activity that created its active session.
                // If the durable active pointer still names this exact session, recover its row from
                // the captured transcript rather than silently dropping the user turn. Never revive
                // a session that was intentionally deleted or superseded by another active chat.
                if (activeId() != id) {
                    AppFileLogger.warn(
                        "ConversationStore",
                        "Skipped task snapshot because its target session no longer exists and is not active: session=${id.take(8)}"
                    )
                    return@withLock false
                }
                val recoveredMessages = normalizeConversationHistory(messages)
                require(recoveredMessages.size <= MAX_MESSAGES) {
                    "Conversation reached the $MAX_MESSAGES-message limit. Export or archive older turns before continuing."
                }
                val firstUserMessage = recoveredMessages.firstOrNull { it.role == "user" }?.content
                val recovered = ConversationSession(
                    id = id,
                    title = firstUserMessage?.takeIf { it.isNotBlank() }
                        ?.trim()?.replace(Regex("\\s+"), " ")?.take(48)
                        ?: "New conversation",
                    agentId = agentId,
                    messages = recoveredMessages
                )
                persistRoom(items + recovered, changedSession = recovered)
                val stored = findFromRoom(id)
                check(stored != null && samePersistedMessages(stored.messages, recoveredMessages)) {
                    "The active conversation could not be recovered and verified in Room."
                }
                AppFileLogger.warn(
                    "ConversationStore",
                    "Recovered a missing active Room session before saving its task transcript: session=${id.take(8)} messages=${stored.messages.size}"
                )
                return@withLock true
            }

            val mergedMessages = normalizeConversationHistory(
                mergeConversationMessages(current.messages, messages)
            )
            require(mergedMessages.size <= MAX_MESSAGES) {
                "Conversation reached the $MAX_MESSAGES-message limit. Export or archive older turns before continuing."
            }
            val firstUserMessage = mergedMessages.firstOrNull { it.role == "user" }?.content
            val title = if (current.title == "New conversation" && !firstUserMessage.isNullOrBlank())
                firstUserMessage.trim().replace(Regex("\\s+"), " ").take(48) else current.title
            val updated = current.copy(
                title = title,
                agentId = agentId,
                messages = mergedMessages,
                updatedAt = System.currentTimeMillis()
            )
            val next = items.map { if (it.id == id) updated else it }
            persistRoom(next, changedSession = updated)

            // Read the exact session back after the Room transaction has completed. Previously
            // this save returned true without checking that normalized child rows were readable.
            val stored = findFromRoom(id)
            check(stored != null && samePersistedMessages(stored.messages, mergedMessages)) {
                "Conversation save did not round-trip through Room; the stored transcript is incomplete."
            }
            AppFileLogger.functionEvent(
                "ConversationStore",
                "saveInRoom",
                "VERIFIED",
                "session=${id.take(8)} messages=${stored.messages.size}"
            )
            true
        }

    private fun samePersistedMessages(
        stored: List<ChatMessage>,
        expected: List<ChatMessage>
    ): Boolean =
        stored.size == expected.size && stored.indices.all { index ->
            stored[index].role == expected[index].role &&
                stored[index].content == expected[index].content &&
                (stored[index].createdAt <= 0L || expected[index].createdAt <= 0L ||
                    stored[index].createdAt == expected[index].createdAt)
        }

    /** Explicit target ID: a stale/missing active ID must never redirect a save into another chat. */
    suspend fun saveActiveInRoom(id: String, messages: List<ChatMessage>, agentId: String): Boolean =
        saveInRoom(id, messages, agentId)

    suspend fun renameInRoom(id: String, title: String) = mutationMutex.withLock {
        val clean = title.trim().take(80)
        require(clean.isNotBlank()) { "Conversation title cannot be empty" }
        val items = listFromRoom()
        val current = items.firstOrNull { it.id == id } ?: error("Conversation not found")
        val updated = current.copy(title = clean, updatedAt = System.currentTimeMillis())
        persistRoom(items.map { if (it.id == id) updated else it }, changedSession = updated)
    }

    suspend fun clearActiveInRoom() {
        val id = activeId() ?: return
        clearInRoom(id)
    }

    /** Clear a specific conversation and return its previous message snapshot for attachment cleanup. */
    suspend fun clearInRoom(id: String): ConversationSession? = mutationMutex.withLock {
        val items = listFromRoom()
        val current = items.firstOrNull { it.id == id } ?: return@withLock null
        val cleared = current.copy(messages = emptyList(), title = "New conversation", updatedAt = System.currentTimeMillis())
        persistRoom(items.map { if (it.id == id) cleared else it }, changedSession = cleared)
        current
    }

    suspend fun deleteInRoom(id: String, fallbackAgentId: String): ConversationSession? = mutationMutex.withLock {
        val remaining = listFromRoom().filterNot { it.id == id }
        val next = if (remaining.isEmpty()) listOf(
            ConversationSession(UUID.randomUUID().toString(), "New conversation", fallbackAgentId)
        ) else remaining
        persistRoom(next)
        val activeId = activeId()
        val active = if (activeId == id || activeId !in next.map { it.id }) next.first()
            else next.first { it.id == activeId }
        persistActiveId(active.id)
        active
    }

    suspend fun importSessionInRoom(title: String, agentId: String, messages: List<ChatMessage>): ConversationSession =
        mutationMutex.withLock {
            require(messages.size <= MAX_MESSAGES)
            require(messages.all { it.role in setOf("user", "assistant") && it.content.length <= 200_000 })
            val importedId = UUID.randomUUID().toString()
            val imported = ConversationSession(
                importedId,
                title.trim().take(80).ifBlank { "Imported conversation" },
                agentId,
                normalizeLegacyTimestamps(importedId, messages)
            )
            persistRoom(listFromRoom() + imported, changedSession = imported)
            persistActiveId(imported.id)
            imported
        }

    private suspend fun persistRoom(
        sessions: List<ConversationSession>,
        changedSession: ConversationSession? = null
    ) {
        val mirror = roomMirror ?: run { persist(sessions); return }
        runCatching { list() }
        if (changedSession != null) mirror.upsertSessionAndWait(toEntity(changedSession))
        else mirror.replaceSessionsAndWait(sessions.map(::toEntity))
        persist(sessions, mirror = false, repairCorruptCache = true)
    }

    suspend fun refreshCompatibilityCacheFromRoom() = mutationMutex.withLock {
        val sessions = listFromRoom()
        persist(sessions, mirror = false, repairCorruptCache = true)
        if (activeId() !in sessions.map { it.id }) {
            persistActiveId(sessions.firstOrNull()?.id)
        }
    }

    private fun toEntity(session: ConversationSession): ConversationSessionEntity {
        val messages = JSONArray()
        require(session.messages.size <= MAX_MESSAGES) { "Conversation exceeds the $MAX_MESSAGES-message limit" }
        session.messages.forEach { message ->
            messages.put(JSONObject().put("role", message.role).put("content", message.content).put("createdAt", message.createdAt))
        }
        // RoomStoreMirror extracts this array into conversation_messages and removes it from the
        // compatibility payload before inserting conversation_sessions.
        val payload = JSONObject().put("id", session.id).put("title", session.title).put("agentId", session.agentId)
            .put("messages", messages).put("createdAt", session.createdAt).put("updatedAt", session.updatedAt)
        return ConversationSessionEntity(session.id, session.title, session.agentId, session.createdAt, session.updatedAt, payload.toString())
    }

    fun activeId(): String? = prefs.getString(KEY_ACTIVE, null)

    /**
     * The active session determines which conversation is restored on the next app launch.
     * Unlike the larger compatibility snapshot, this single pointer is small and must reach
     * disk before a Project chat can be considered safely backgrounded.
     */
    private fun persistActiveId(id: String?) {
        val editor = prefs.edit()
        if (id.isNullOrBlank()) editor.remove(KEY_ACTIVE) else editor.putString(KEY_ACTIVE, id)
        if (!editor.commit()) {
            Log.e("ConversationStore", "Could not synchronously persist the active conversation ID.")
        }
    }

    fun active(): ConversationSession? {
        val id = activeId()
        return list().firstOrNull { it.id == id } ?: list().firstOrNull()
    }

    fun ensureInitialized(defaultAgentId: String, legacyMessages: List<ChatMessage>) {
        if (list().isNotEmpty()) {
            if (active() == null) activate(list().first().id)
            return
        }
        val initialId = UUID.randomUUID().toString()
        val initial = ConversationSession(
            id = initialId,
            title = legacyMessages.firstOrNull { it.role == "user" }?.content?.take(48) ?: "New conversation",
            agentId = defaultAgentId,
            messages = normalizeLegacyTimestamps(initialId, legacyMessages)
        )
        persist(listOf(initial))
        persistActiveId(initial.id)
    }

    fun create(agentId: String): ConversationSession {
        val session = ConversationSession(UUID.randomUUID().toString(), "New conversation", agentId)
        persist(list() + session)
        persistActiveId(session.id)
        return session
    }

    fun activate(id: String): ConversationSession {
        val session = list().firstOrNull { it.id == id } ?: error("Conversation not found")
        persistActiveId(id)
        return session
    }

    fun saveActive(messages: List<ChatMessage>, agentId: String) {
        val current = active() ?: create(agentId)
        val firstUserMessage = messages.firstOrNull { it.role == "user" }?.content
        val title = if (current.title == "New conversation" && !firstUserMessage.isNullOrBlank()) {
            firstUserMessage.trim().replace(Regex("\\s+"), " ").take(48)
        } else current.title
        val updated = current.copy(
            title = title,
            agentId = agentId,
            messages = normalizeConversationHistory(mergeConversationMessages(current.messages, messages)).also {
                require(it.size <= MAX_MESSAGES) { "Conversation reached the $MAX_MESSAGES-message limit" }
            },
            updatedAt = System.currentTimeMillis()
        )
        persist(list().filterNot { it.id == current.id } + updated)
    }

    fun rename(id: String, title: String) {
        val clean = title.trim().take(80)
        require(clean.isNotBlank()) { "Conversation title cannot be empty" }
        persist(list().map { if (it.id == id) it.copy(title = clean, updatedAt = System.currentTimeMillis()) else it })
    }

    fun clearActive() {
        val current = active() ?: return
        persist(list().map { if (it.id == current.id) it.copy(messages = emptyList(), title = "New conversation", updatedAt = System.currentTimeMillis()) else it })
    }

    fun delete(id: String, fallbackAgentId: String): ConversationSession? {
        val remaining = list().filterNot { it.id == id }
        if (remaining.isEmpty()) {
            val replacement = ConversationSession(UUID.randomUUID().toString(), "New conversation", fallbackAgentId)
            persist(listOf(replacement))
            persistActiveId(replacement.id)
            return replacement
        }
        persist(remaining)
        if (activeId() == id) persistActiveId(remaining.first().id)
        return active()
    }

    fun importSession(title: String, agentId: String, messages: List<ChatMessage>): ConversationSession {
        require(messages.size <= MAX_MESSAGES)
        require(messages.all { it.role in setOf("user", "assistant") && it.content.length <= 200_000 })
        val importedId = UUID.randomUUID().toString()
        val imported = ConversationSession(importedId, title.trim().take(80).ifBlank { "Imported conversation" }, agentId,
            normalizeLegacyTimestamps(importedId, messages))
        persist(list() + imported)
        persistActiveId(imported.id)
        return imported
    }

    @Synchronized
    private fun persist(
        sessions: List<ConversationSession>,
        mirror: Boolean = true,
        repairCorruptCache: Boolean = false
    ) {
        check(!mirror || roomMirror == null) {
            "This store is Room-backed. Use the suspend InRoom mutation methods instead of synchronous writes."
        }
        if (repairCorruptCache) {
            unreadablePreferenceRoot = null
            malformedPreferenceEntries.clear()
        } else {
            check(unreadablePreferenceRoot == null) {
                "Conversation preferences are unreadable. Recover from Room before writing."
            }
        }
        val array = JSONArray()
        val roomRows = mutableListOf<ConversationSessionEntity>()
        sessions.forEach { session ->
            val payload = if (roomMirror == null) toEntity(session).payloadJson else {
                // Room owns normalized message bodies; SharedPreferences keep only lightweight metadata.
                JSONObject().put("id", session.id).put("title", session.title).put("agentId", session.agentId)
                    .put("createdAt", session.createdAt).put("updatedAt", session.updatedAt).toString()
            }
            array.put(JSONObject(payload))
            if (mirror) roomRows += toEntity(session)
        }
        malformedPreferenceEntries.forEach { entry ->
            val opaqueId = (entry as? JSONObject)?.optString("id")?.takeIf { it.isNotBlank() }
            if (opaqueId == null || sessions.none { it.id == opaqueId }) array.put(entry)
        }
        prefs.edit().putString(KEY_SESSIONS, array.toString()).apply()
        if (mirror) roomMirror?.replaceSessions(roomRows)
    }

    companion object {
        private const val KEY_SESSIONS = "sessions_json"
        private const val KEY_ACTIVE = "active_session_id"
        private const val KEY_SESSIONS_CORRUPT_BACKUP = "sessions_json_corrupt_backup"
        private const val LEGACY_TIMESTAMP_BASE = Long.MIN_VALUE / 2
        private const val LEGACY_TIMESTAMP_STRIDE = 500
        /** Messages kept per conversation (was 100). Only a character-bounded window is sent to the model. */
        const val MAX_MESSAGES = 5_000
    }
}
