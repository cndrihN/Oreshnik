package com.cndrih.oreshnik.tools

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Keeps a bounded, reviewable set of proposed file changes outside the project tree.
 * Applying a set validates every original before touching any file and rolls back on failure.
 */
class WorkspaceChangeSetStore(context: Context) {
    data class Change(val path: String, val action: String, val bytes: Int, val isNew: Boolean)

    private val root = File(context.getExternalFilesDir("workspace") ?: File(context.filesDir, "workspace"), "projects")
        .apply { mkdirs() }
    private val manifest = File(context.filesDir, "workspace-change-set.json")
    private val workspaceAccess = WorkspaceFolderAccess(context)

    @Synchronized
    fun list(): List<Change> = readManifest().let { json ->
        val entries = json.optJSONArray("changes") ?: JSONArray()
        (0 until entries.length()).map { index ->
            val item = entries.getJSONObject(index)
            val content = item.optString("content")
            Change(item.getString("path"), item.getString("action"), content.toByteArray(Charsets.UTF_8).size, item.isNull("baseline"))
        }.sortedBy { it.path }
    }

    @Synchronized
    fun stageWrite(path: String, content: String): String {
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES) { "A staged file cannot exceed 1 MB" }
        val target = resolve(path)
        require(!target.exists() || target.isFile) { "Only regular files can be staged" }
        require(!target.exists() || target.length() <= MAX_FILE_BYTES) { "Existing file exceeds the 1 MB staging limit" }
        val json = readManifest()
        val entries = json.optJSONArray("changes") ?: JSONArray()
        val existing = find(entries, path)
        val baseline = when {
            existing != null && existing.isNull("baseline") -> null
            existing != null -> existing.getString("baseline")
            target.exists() -> hash(target.readBytes())
            else -> null
        }
        val item = JSONObject().put("path", path).put("action", "write").put("content", content)
        if (baseline == null) item.put("baseline", JSONObject.NULL) else item.put("baseline", baseline)
        put(entries, item)
        saveManifest(json.put("changes", entries))
        return "Staged write for $path"
    }

    @Synchronized
    fun stageDelete(path: String): String {
        val target = resolve(path)
        val json = readManifest()
        val entries = json.optJSONArray("changes") ?: JSONArray()
        val existing = find(entries, path)
        val baseline = when {
            existing != null && existing.isNull("baseline") -> null
            existing != null -> existing.getString("baseline")
            else -> {
                require(target.exists() && target.isFile) { "Only an existing file can be staged for deletion" }
                require(target.length() <= MAX_FILE_BYTES) { "Existing file exceeds the 1 MB staging limit" }
                hash(target.readBytes())
            }
        }
        if (baseline == null) {
            remove(entries, path)
            saveManifest(json.put("changes", entries))
            return "Removed newly-created $path from the staged set"
        }
        val item = JSONObject().put("path", path).put("action", "delete").put("content", "")
            .put("baseline", baseline)
        put(entries, item)
        saveManifest(json.put("changes", entries))
        return "Staged deletion for $path"
    }

    @Synchronized
    fun preview(path: String): Pair<String, String> {
        val entries = readManifest().optJSONArray("changes") ?: JSONArray()
        val item = find(entries, path) ?: error("No staged change exists for $path")
        val target = resolve(path)
        val before = if (target.isFile && target.length() <= MAX_FILE_BYTES) target.readText(Charsets.UTF_8) else ""
        val after = if (item.optString("action") == "write") item.optString("content") else ""
        return before to after
    }

    @Synchronized
    fun discard(path: String? = null): String {
        if (path.isNullOrBlank()) {
            manifest.delete()
            return "Discarded all staged changes"
        }
        val json = readManifest()
        val entries = json.optJSONArray("changes") ?: JSONArray()
        remove(entries, path)
        saveManifest(json.put("changes", entries))
        return "Discarded staged change for $path"
    }

    fun apply(): String = workspaceAccess.mutateLocalAndSync {
        synchronized(this) { applyChanges() }
    }

    private fun applyChanges(): String {
        val json = readManifest()
        val entries = json.optJSONArray("changes") ?: JSONArray()
        require(entries.length() in 1..MAX_CHANGES) { "There are no staged changes to apply" }
        data class Operation(val path: String, val action: String, val target: File, val content: String, val baseline: String?)
        val operations = (0 until entries.length()).map { index ->
            val item = entries.getJSONObject(index)
            val path = item.getString("path")
            val target = resolve(path)
            val baseline = if (item.isNull("baseline")) null else item.getString("baseline")
            val content = item.optString("content")
            require(content.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES) { "Staged content for $path exceeds 1 MB" }
            val action = item.getString("action")
            require(action == "write" || action == "delete") { "Invalid staged action for $path" }
            if (baseline == null) require(!target.exists()) { "$path was created after it was staged; no files were changed" }
            else require(target.isFile && target.length() <= MAX_FILE_BYTES && hash(target.readBytes()) == baseline) {
                "$path changed after it was staged; no files were changed. Restage it to review the latest version."
            }
            Operation(path, action, target, content, baseline)
        }
        val snapshots = operations.associate { it.path to (if (it.target.exists()) it.target.readBytes() else null) }
        val completed = mutableListOf<Operation>()
        try {
            operations.forEach { operation ->
                operation.target.parentFile?.let { require(it.exists() || it.mkdirs()) { "Cannot create parent directory for ${operation.path}" } }
                if (operation.action == "delete") {
                    require(operation.target.delete()) { "Unable to delete ${operation.path}" }
                } else {
                    val temp = File(operation.target.parentFile, operation.target.name + ".aicn-stage-tmp")
                    temp.writeText(operation.content, Charsets.UTF_8)
                    require(temp.renameTo(operation.target)) { "Unable to replace ${operation.path}" }
                }
                completed.add(operation)
            }
        } catch (error: Exception) {
            completed.asReversed().forEach { operation ->
                runCatching {
                    val previous = snapshots[operation.path]
                    if (previous == null) operation.target.delete()
                    else operation.target.writeBytes(previous)
                }
            }
            throw IllegalStateException("Apply failed; completed file operations were rolled back: ${error.message}", error)
        }
        manifest.delete()
        return "Applied ${operations.size} staged file changes"
    }

    private fun resolve(path: String): File {
        require(path.isNotBlank() && !path.startsWith("/") && !path.contains('\\')) { "Use a relative workspace path" }
        val base = root.canonicalFile
        val target = File(base, path).canonicalFile
        require(target.path.startsWith(base.path + File.separator)) { "Path escapes the project workspace" }
        return target
    }

    private fun readManifest(): JSONObject {
        if (!manifest.exists()) return JSONObject().put("version", 1).put("changes", JSONArray())
        require(manifest.length() <= MAX_MANIFEST_BYTES) { "Staged change manifest is too large" }
        val json = JSONObject(manifest.readText(Charsets.UTF_8))
        require(json.optInt("version") == 1) { "Unsupported staged change manifest version" }
        return json
    }

    private fun saveManifest(json: JSONObject) {
        val entries = json.optJSONArray("changes") ?: JSONArray()
        require(entries.length() <= MAX_CHANGES) { "A maximum of $MAX_CHANGES files can be staged" }
        val total = (0 until entries.length()).sumOf { entries.getJSONObject(it).optString("content").toByteArray(Charsets.UTF_8).size }
        require(total <= MAX_TOTAL_BYTES) { "Staged changes exceed the 5 MB total limit" }
        val temp = File(manifest.parentFile, manifest.name + ".tmp")
        temp.writeText(json.toString(), Charsets.UTF_8)
        require(temp.renameTo(manifest) || run {
            manifest.delete()
            temp.renameTo(manifest)
        }) { "Unable to persist staged changes" }
    }

    private fun find(entries: JSONArray, path: String): JSONObject? =
        (0 until entries.length()).map { entries.getJSONObject(it) }.firstOrNull { it.optString("path") == path }

    private fun put(entries: JSONArray, item: JSONObject) {
        remove(entries, item.getString("path"))
        entries.put(item)
    }

    private fun remove(entries: JSONArray, path: String) {
        for (index in entries.length() - 1 downTo 0) {
            if (entries.getJSONObject(index).optString("path") == path) entries.remove(index)
        }
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX_FILE_BYTES = 1_048_576
        private const val MAX_TOTAL_BYTES = 5_242_880
        private const val MAX_MANIFEST_BYTES = 5_500_000
        private const val MAX_CHANGES = 30
    }
}
