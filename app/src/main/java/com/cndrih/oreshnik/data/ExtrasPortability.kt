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
        val extras = store.get(sessionId, role, createdAt)
        if (!MessageExtrasBackupCodec.hasPortableContent(extras)) return null
        val files = JSONArray()
        val payload = MessageExtrasBackupCodec.encode(sessionId, role, createdAt, extras) { path ->
            if (path.isBlank()) "" else File(path).name.also { embed(path, files, budget) }
        }
        return payload.put("files", files)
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
    fun validate(item: JSONObject) = MessageExtrasBackupCodec.validate(item)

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
        item.optJSONArray("richResults")?.let { richResults ->
            for (i in 0 until richResults.length()) {
                mappedName(richResults.optJSONObject(i)?.optString("localFile").orEmpty())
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

        val decoded = MessageExtrasBackupCodec.decode(item, sessionId) { rawName ->
            val name = mappedName(rawName)
            if (name.isBlank()) "" else File(dir, name).takeIf { it.isFile }?.absolutePath.orEmpty()
        }
        store.put(sessionId, item.getString("role"), item.getLong("createdAt"), decoded, persist)
    }
}
