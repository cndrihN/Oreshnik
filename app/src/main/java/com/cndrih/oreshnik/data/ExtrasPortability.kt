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
        val importedNames = LinkedHashMap<String, String>()
        fun safeName(raw: String): String = File(raw).name
        fun mappedName(raw: String): String {
            val original = safeName(raw)
            if (original.isBlank() || original.startsWith(".")) return ""
            return importedNames.getOrPut(original) {
                // Always use a fresh destination name, not just when a collision is already
                // visible. This avoids overwriting and closes the exists()/rename race.
                val extension = original.substringAfterLast('.', "")
                    .takeIf { it.matches(Regex("[A-Za-z0-9]{1,10}")) }
                    ?.let { ".$it" }.orEmpty()
                "oreshnik-import-" + java.util.UUID.randomUUID() + extension
            }
        }

        val attachmentArray = item.optJSONArray("attachments")
        // Reserve unique names for every attachment reference, even when the backup omitted
        // the file bytes. Never let a missing attachment accidentally bind to an older same-named file.
        if (attachmentArray != null) {
            for (i in 0 until attachmentArray.length()) {
                val attachment = attachmentArray.optJSONObject(i) ?: continue
                mappedName(attachment.optString("file"))
                mappedName(attachment.optString("thumb"))
            }
        }

        val filesArray = item.optJSONArray("files")
        if (filesArray != null) {
            for (i in 0 until filesArray.length()) {
                val entry = filesArray.optJSONObject(i) ?: continue
                val name = mappedName(entry.optString("name"))
                if (name.isBlank()) continue
                val bytes = runCatching { Base64.decode(entry.optString("data"), Base64.DEFAULT) }.getOrNull() ?: continue
                if (bytes.size > MAX_FILE_BYTES) continue
                val target = File(dir, name)
                if (target.exists()) throw IllegalStateException("Attachment import target already exists; refusing to overwrite it.")
                val temp = File(dir, ".import-" + java.util.UUID.randomUUID() + ".tmp")
                try {
                    temp.writeBytes(bytes)
                    if (!temp.renameTo(target)) throw IllegalStateException("Unable to publish imported attachment '$name'.")
                } finally {
                    if (temp.exists()) temp.delete()
                }
            }
        }

        val attachments = attachmentArray?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val file = mappedName(o.optString("file"))
                val thumb = mappedName(o.optString("thumb"))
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
