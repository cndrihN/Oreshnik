package com.cndrih.oreshnik.data

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Portable form of per-message extras (thinking steps, thumbs feedback, attachments) so database backups and
 * conversation exports carry them. Small attachment files are embedded as Base64 within a size budget; anything over
 * budget keeps its record (name, kind) but not the file, and shows as a placeholder after import.
 */
object ExtrasPortability {
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024

    class Budget(var remainingChars: Long)

    fun export(context: Context, store: MessageExtrasStore, sessionId: String, role: String, createdAt: Long, budget: Budget): JSONObject? {
        val e = store.get(sessionId, role, createdAt)
        if (e.steps.isEmpty() && e.feedback == 0 && e.attachments.isEmpty() && e.seconds == 0) return null
        val attachments = JSONArray()
        val files = JSONArray()
        e.attachments.forEach { a ->
            attachments.put(JSONObject().put("kind", a.kind).put("name", a.name)
                .put("file", File(a.path).name).put("thumb", if (a.thumb.isBlank()) "" else File(a.thumb).name)
                .put("videoStartMs", a.videoStartMs).put("videoEndMs", a.videoEndMs))
            embed(a.path, files, budget)
            if (a.thumb.isNotBlank()) embed(a.thumb, files, budget)
        }
        return JSONObject().put("sessionId", sessionId).put("role", role).put("createdAt", createdAt)
            .put("steps", JSONArray(e.steps)).put("feedback", e.feedback).put("seconds", e.seconds)
            .put("attachments", attachments).put("files", files)
    }

    private fun embed(path: String, files: JSONArray, budget: Budget) {
        val f = File(path)
        if (!f.isFile || f.length() > MAX_FILE_BYTES) return
        val chars = f.length() * 4 / 3 + 8
        if (budget.remainingChars < chars) return
        budget.remainingChars -= chars
        files.put(JSONObject().put("name", f.name).put("data", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)))
    }

    /** Validate only (no side effects): throws IllegalArgumentException on a malformed record. */
    fun validate(item: JSONObject) {
        require(item.optString("role") in setOf("user", "assistant")) { "Invalid extras record" }
        require(item.has("createdAt")) { "Invalid extras record" }
        if (item.has("sessionId")) require(item.optString("sessionId").isNotBlank()) { "Invalid extras record" }
    }

    /** Writes embedded files into app storage and saves the extras record. Names are reduced to a bare file name. */
    fun import(context: Context, store: MessageExtrasStore, item: JSONObject, persist: Boolean = true, sessionIdOverride: String? = null) {
        validate(item)
        val sessionId = sessionIdOverride?.takeIf { it.isNotBlank() }
            ?: item.optString("sessionId").takeIf { it.isNotBlank() }
            ?: MessageExtrasStore.UNASSIGNED_SESSION_ID
        val dir = AttachmentUtils.dir(context)
        item.optJSONArray("files")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = File(o.optString("name")).name
                if (name.isBlank() || name.startsWith(".")) continue
                val bytes = runCatching { Base64.decode(o.optString("data"), Base64.DEFAULT) }.getOrNull() ?: continue
                if (bytes.size > MAX_FILE_BYTES) continue
                File(dir, name).writeBytes(bytes)
            }
        }
        val attachments = item.optJSONArray("attachments")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val file = File(o.optString("file")).name
                val thumb = File(o.optString("thumb")).name
                Attachment(
                    path = if (file.isBlank()) "" else File(dir, file).absolutePath,
                    kind = o.optString("kind"), name = o.optString("name"),
                    thumb = if (thumb.isBlank()) "" else File(dir, thumb).absolutePath,
                    videoStartMs = o.optLong("videoStartMs", 0L),
                    videoEndMs = o.optLong("videoEndMs", -1L)
                )
            }
        }.orEmpty()
        val steps = item.optJSONArray("steps")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        store.put(
            sessionId, item.getString("role"), item.getLong("createdAt"),
            MessageExtras(steps, item.optInt("feedback", 0).coerceIn(-1, 1), attachments, item.optInt("seconds", 0)),
            persist
        )
    }
}
