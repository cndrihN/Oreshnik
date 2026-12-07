package com.cndrih.oreshnik.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** A file attached to a message. Descriptive metadata is extracted locally and stored with the record. */
data class Attachment(
    val path: String,
    val kind: String,
    val name: String,
    val thumb: String = "",
    val videoStartMs: Long = 0L,
    val videoEndMs: Long = -1L,
    val metadata: String = ""
)

/**
 * Per-message extras that do not fit the plain role/content chat history:
 * - steps: the "thinking" progress timeline (format "kind|text", kind = note | model | tool | web)
 * - feedback: 1 = thumbs up, -1 = thumbs down, 0 = none
 * - attachments: files shown on (and sent with) a user message
 *
 * Stored separately (SharedPreferences) so the existing Room schema does not need a migration.
 * In incognito mode extras are only kept in memory.
 */
data class MessageExtras(
    val steps: List<String> = emptyList(),
    val feedback: Int = 0,
    val attachments: List<Attachment> = emptyList(),
    val seconds: Int = 0,
    val richResults: List<RichResult> = emptyList(),
    /** Compact continuity notes written only after a model reports a context-window overflow. */
    val contextSummary: String = "",
    /** Latest persisted chat-message timestamp already covered by contextSummary. */
    val contextSummaryThroughTimestamp: Long = 0L
)

class MessageExtrasStore(context: Context) {
    private val prefs = context.getSharedPreferences("message_extras_v1", Context.MODE_PRIVATE)
    private val memory = mutableMapOf<String, MessageExtras>()

    /** Include the owning conversation in every new key to prevent cross-chat collisions. */
    fun storageKey(sessionId: String, role: String, createdAt: Long): String =
        "session_${sessionId}_${role}_${createdAt}"

    private fun legacyKey(role: String, createdAt: Long): String = "${role}_${createdAt}"

    @Synchronized
    fun get(sessionId: String, role: String, createdAt: Long): MessageExtras {
        val k = storageKey(sessionId, role, createdAt)
        memory[k]?.let { return it }
        var raw = prefs.getString(k, null)
        if (raw == null && sessionId != INCOGNITO_SESSION_ID) {
            // One-time best-effort migration of the old unscoped record. It is consumed once so
            // the same legacy key cannot be applied to messages in two different conversations.
            val legacy = legacyKey(role, createdAt)
            raw = prefs.getString(legacy, null)
            if (raw != null) {
                val committed = prefs.edit().putString(k, raw).remove(legacy).commit()
                if (!committed) raw = null
            }
        }
        return raw?.let { runCatching { parse(JSONObject(it)) }.getOrNull() } ?: MessageExtras()
    }

    @Synchronized
    fun put(sessionId: String, role: String, createdAt: Long, extras: MessageExtras, persist: Boolean) {
        val k = storageKey(sessionId, role, createdAt)
        if (persist) {
            memory.remove(k)
            prefs.edit().putString(k, toJson(extras).toString()).apply()
        } else {
            memory[k] = extras
        }
    }

    @Synchronized
    fun update(
        sessionId: String,
        role: String,
        createdAt: Long,
        persist: Boolean,
        transform: (MessageExtras) -> MessageExtras
    ) {
        put(sessionId, role, createdAt, transform(get(sessionId, role, createdAt)), persist)
    }

    @Synchronized
    fun clearMemory() = memory.clear()

    /** Forget one message's extras (steps, feedback, attachment records). Attachment files are not touched here. */
    @Synchronized
    fun remove(sessionId: String, role: String, createdAt: Long) {
        val k = storageKey(sessionId, role, createdAt)
        memory.remove(k)
        prefs.edit().remove(k).apply()
    }

    /** Raw JSON records keyed by the session-qualified storage key. */
    @Synchronized
    fun allPersisted(): Map<String, String> =
        prefs.all.entries.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    /** Files referenced by transient in-memory extras owned by the session being deleted. */
    @Synchronized
    fun inMemoryFilesFor(sessionId: String): List<String> {
        val prefix = "session_${sessionId}_"
        return memory.filterKeys { it.startsWith(prefix) }.values.flatMap { extras ->
            extras.attachments.flatMap { listOf(it.path, it.thumb) } +
                extras.richResults.map { it.localPath }
        }.filter { it.isNotBlank() }
    }

    /** Files referenced by transient in-memory extras, excluding the session being deleted. */
    @Synchronized
    fun inMemoryFilesExcluding(sessionId: String): List<String> {
        val prefix = "session_${sessionId}_"
        return memory.filterKeys { !it.startsWith(prefix) }.values.flatMap { extras ->
            extras.attachments.flatMap { listOf(it.path, it.thumb) } +
                extras.richResults.map { it.localPath }
        }.filter { it.isNotBlank() }
    }

    /** Remove every record owned by a session, including stale keys for messages no longer in its history. */
    @Synchronized
    fun removeSession(sessionId: String) {
        val prefix = "session_${sessionId}_"
        memory.keys.filter { it.startsWith(prefix) }.forEach(memory::remove)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        editor.apply()
    }

    /** Every app-private file currently referenced by persisted or transient message extras. */
    @Synchronized
    fun allFileReferences(): List<String> =
        prefs.all.values.filterIsInstance<String>().flatMap(::filesIn) +
            memory.values.flatMap(::fileReferences).filter { it.isNotBlank() }

    /**
     * Remove stale conversation-owned records after a full database restore. Incognito and
     * unassigned composer records are transient and are deliberately preserved.
     */
    @Synchronized
    fun retainSessionRecords(keepKeys: Set<String>) {
        val transientPrefixes = listOf(
            "session_${INCOGNITO_SESSION_ID}_",
            "session_${UNASSIGNED_SESSION_ID}_"
        )
        fun shouldRemove(key: String): Boolean {
            val staleConversationKey = key.startsWith("session_") &&
                key !in keepKeys &&
                transientPrefixes.none { prefix -> key.startsWith(prefix) }
            // Remove the pre-session-key migration format too; it cannot be associated safely
            // with the imported set of conversations and otherwise keeps stale file references alive.
            val staleLegacyKey = Regex("^(user|assistant)_[0-9]+$").matches(key)
            return staleConversationKey || staleLegacyKey
        }

        memory.keys.filter(::shouldRemove).forEach(memory::remove)
        val editor = prefs.edit()
        prefs.all.keys.filter(::shouldRemove).forEach(editor::remove)
        editor.apply()
    }

    /** Attachment files (and video thumbnails) referenced by a raw persisted record. */
    fun filesIn(raw: String): List<String> = runCatching {
        parse(JSONObject(raw)).let { extras ->
            extras.attachments.flatMap { listOf(it.path, it.thumb) } +
                extras.richResults.map { it.localPath }
        }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    private fun fileReferences(extras: MessageExtras): List<String> =
        extras.attachments.flatMap { listOf(it.path, it.thumb) } +
            extras.richResults.map { it.localPath }

    private fun toJson(e: MessageExtras) = JSONObject()
        .put("steps", JSONArray(e.steps.takeLast(120)))
        .put("feedback", e.feedback)
        .put("seconds", e.seconds)
        .put("contextSummary", e.contextSummary.take(6_000))
        .put("contextSummaryThroughTimestamp", e.contextSummaryThroughTimestamp)
        .put("richResults", JSONArray().also { arr ->
            e.richResults.take(24).forEach { item ->
                arr.put(JSONObject()
                    .put("kind", item.kind).put("title", item.title).put("description", item.description)
                    .put("url", item.url).put("previewUrl", item.previewUrl).put("sourceUrl", item.sourceUrl)
                    .put("source", item.source).put("mimeType", item.mimeType).put("extension", item.extension)
                    .put("packageName", item.packageName).put("localPath", item.localPath).put("sizeBytes", item.sizeBytes)
                    .put("searchUrl", item.searchUrl))
            }
        })
        .put("attachments", JSONArray().also { arr ->
            e.attachments.forEach {
                arr.put(JSONObject().put("path", it.path).put("kind", it.kind).put("name", it.name).put("thumb", it.thumb)
                    .put("videoStartMs", it.videoStartMs).put("videoEndMs", it.videoEndMs).put("metadata", it.metadata.take(8_000)))
            }
        })

    private fun parse(o: JSONObject): MessageExtras {
        val steps = o.optJSONArray("steps")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        val atts = o.optJSONArray("attachments")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                a.optJSONObject(i)?.let { Attachment(
                    it.optString("path"), it.optString("kind"), it.optString("name"), it.optString("thumb"),
                    it.optLong("videoStartMs", 0L), it.optLong("videoEndMs", -1L), it.optString("metadata")
                ) }
            }
        }.orEmpty()
        val rich = o.optJSONArray("richResults")?.let { a ->
            (0 until minOf(a.length(), 24)).mapNotNull { i ->
                a.optJSONObject(i)?.let { item ->
                    RichResult(
                        kind = item.optString("kind", "file"),
                        title = item.optString("title"),
                        description = item.optString("description"),
                        url = item.optString("url"),
                        previewUrl = item.optString("previewUrl"),
                        sourceUrl = item.optString("sourceUrl"),
                        source = item.optString("source"),
                        mimeType = item.optString("mimeType"),
                        extension = item.optString("extension"),
                        packageName = item.optString("packageName"),
                        localPath = item.optString("localPath"),
                        sizeBytes = item.optLong("sizeBytes"),
                        searchUrl = item.optString("searchUrl")
                    )
                }
            }
        }.orEmpty()
        return MessageExtras(
            steps, o.optInt("feedback", 0), atts, o.optInt("seconds", 0), rich,
            o.optString("contextSummary").take(6_000), o.optLong("contextSummaryThroughTimestamp", 0L)
        )
    }

    companion object {
        const val INCOGNITO_SESSION_ID = "__incognito__"
        const val UNASSIGNED_SESSION_ID = "__unassigned__"
    }
}
