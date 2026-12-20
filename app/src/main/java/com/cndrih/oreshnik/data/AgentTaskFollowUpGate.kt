package com.cndrih.oreshnik.data

/**
 * Serializes follow-up acceptance against the model's final-response decision.
 *
 * A follow-up is accepted only while the active task is open. drain(closeWhenEmpty = true)
 * closes the gate in the same critical section in which it observes an empty queue, so a
 * late composer event cannot be silently appended after the last model round.
 */
internal class AgentTaskFollowUpGate {
    private val lock = Any()
    private val pending = ArrayDeque<ChatMessage>()
    private var accepting = false

    fun begin() = synchronized(lock) {
        pending.clear()
        accepting = true
    }

    fun isAccepting(): Boolean = synchronized(lock) { accepting }

    fun offer(message: ChatMessage): Boolean = synchronized(lock) {
        if (!accepting) return@synchronized false
        // Timestamp is the stable message key used by attachments, task placeholders and Room.
        if (pending.any { it.createdAt == message.createdAt }) return@synchronized false
        pending.addLast(message)
        true
    }

    /**
     * Return every queued message once. When closeWhenEmpty is true, the empty observation and
     * transition to closed are atomic with offer(), eliminating the finish/follow-up race.
     */
    fun drain(closeWhenEmpty: Boolean = false): List<ChatMessage> = synchronized(lock) {
        if (pending.isEmpty()) {
            if (closeWhenEmpty) accepting = false
            return@synchronized emptyList()
        }
        buildList {
            while (pending.isNotEmpty()) add(pending.removeFirst())
        }
    }

    /** Close an interrupted/finished task and return any final queued messages exactly once. */
    fun closeAndDrain(): List<ChatMessage> = synchronized(lock) {
        accepting = false
        buildList {
            while (pending.isNotEmpty()) add(pending.removeFirst())
        }
    }
}

/**
 * Debounces duplicate delivery of the same composer submission (for example overlapping IME
 * and send-button callbacks) without suppressing different follow-up text.
 */
internal class ChatSubmissionGate(
    private val duplicateWindowMs: Long = 850L
) {
    private data class Submission(val fingerprint: String, val elapsedRealtime: Long)

    // Each conversation keeps its own debounce window so an identical message submitted in a
    // different session while two tasks run concurrently is never suppressed.
    private val lastByScope = HashMap<String, Submission>()

    @Synchronized
    fun accept(fingerprint: String, elapsedRealtime: Long, scopeKey: String = ""): Boolean {
        require(fingerprint.isNotBlank())
        val previous = lastByScope[scopeKey]
        if (previous != null && previous.fingerprint == fingerprint) {
            val elapsed = elapsedRealtime - previous.elapsedRealtime
            if (elapsed in 0..duplicateWindowMs) return false
        }
        lastByScope[scopeKey] = Submission(fingerprint, elapsedRealtime)
        if (lastByScope.size > MAX_SCOPES) {
            val cutoff = elapsedRealtime - duplicateWindowMs
            lastByScope.keys.filter { key ->
                key != scopeKey && (lastByScope[key]?.elapsedRealtime ?: Long.MIN_VALUE) < cutoff
            }.forEach(lastByScope::remove)
        }
        return true
    }

    companion object {
        private const val MAX_SCOPES = 64
    }
}
