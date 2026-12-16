package com.cndrih.oreshnik.projects

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ProjectFile(val id: String, val name: String, val content: String, val addedAt: Long)

data class Project(
    val id: String,
    val name: String,
    val description: String = "",
    val instructions: String = "",
    val memory: String = "",
    val useAccountMemory: Boolean = true,
    val autoMemory: Boolean = true,
    val memoryUpdatedAt: Long = 0,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val files: List<ProjectFile> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Claude-style projects: a name + description, custom instructions, text context files and project memory.
 * Chats are linked to a project by session id. Stored device-locally in SharedPreferences.
 */
class ProjectStore(context: Context) {
    private val prefs = context.getSharedPreferences("projects_v1", Context.MODE_PRIVATE)

    fun list(): List<Project> = runCatching {
        val array = JSONArray(prefs.getString(KEY_PROJECTS, "[]") ?: "[]")
        (0 until array.length()).map { parse(array.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun get(id: String?): Project? = if (id == null) null else list().firstOrNull { it.id == id }

    fun create(name: String, description: String): Project {
        val clean = name.trim().take(80)
        require(clean.isNotBlank()) { "Project name cannot be empty" }
        val project = Project(UUID.randomUUID().toString(), clean, description.trim().take(500))
        save(list() + project)
        return project
    }

    fun update(id: String, change: (Project) -> Project) {
        save(list().map { if (it.id == id) change(it).copy(updatedAt = System.currentTimeMillis()) else it })
    }

    fun delete(id: String) {
        save(list().filterNot { it.id == id })
        val links = links().filterValues { it != id }
        check(prefs.edit().putString(KEY_LINKS, JSONObject(links as Map<*, *>).toString()).commit()) {
            "Could not remove deleted project chat associations"
        }
    }

    fun addFile(id: String, name: String, content: String) {
        require(content.length <= MAX_FILE_CHARS) { "File is too large (max ${MAX_FILE_CHARS / 1000} KB of text)" }
        update(id) { it.copy(files = it.files + ProjectFile(UUID.randomUUID().toString(), name.trim().ifBlank { "Untitled" }, content, System.currentTimeMillis())) }
    }

    fun updateFile(id: String, fileId: String, name: String, content: String) {
        require(content.length <= MAX_FILE_CHARS) { "File is too large (max ${MAX_FILE_CHARS / 1000} KB of text)" }
        update(id) { p -> p.copy(files = p.files.map { if (it.id == fileId) it.copy(name = name.trim().ifBlank { it.name }, content = content) else it }) }
    }

    fun removeFile(id: String, fileId: String) = update(id) { p -> p.copy(files = p.files.filterNot { it.id == fileId }) }

    // ---- chat <-> project links ----
    @Synchronized
    private fun links(): Map<String, String> = runCatching {
        val json = JSONObject(prefs.getString(KEY_LINKS, "{}") ?: "{}")
        json.keys().asSequence().associateWith { json.getString(it) }
    }.getOrDefault(emptyMap())

    fun projectOf(sessionId: String?): String? = if (sessionId == null) null else links()[sessionId]

    @Synchronized
    fun link(sessionId: String, projectId: String?) {
        val map = links().toMutableMap()
        if (projectId == null) map.remove(sessionId) else map[sessionId] = projectId
        check(prefs.edit().putString(KEY_LINKS, JSONObject(map as Map<*, *>).toString()).commit()) {
            "Could not save the project chat association"
        }
        if (projectId != null) update(projectId) { it }
    }

    fun sessionIds(projectId: String): Set<String> = links().filterValues { it == projectId }.keys

    // ---- pinned chats ----
    fun pinnedChats(): Set<String> = prefs.getStringSet(KEY_PINNED_CHATS, emptySet()).orEmpty()
    fun togglePinnedChat(sessionId: String): Boolean {
        val set = pinnedChats().toMutableSet()
        val pinned = if (sessionId in set) { set.remove(sessionId); false } else { set.add(sessionId); true }
        prefs.edit().putStringSet(KEY_PINNED_CHATS, set).apply()
        return pinned
    }

    /** Text appended to the system prompt for chats inside [project]. Context is capped to protect the context window. */
    fun promptFor(project: Project): String = buildString {
        append("## Project: ").append(project.name).append('\n')
        if (project.description.isNotBlank()) append(project.description).append("\n\n")
        append("You are working inside this project. Everything below applies to this conversation.\n")
        if (project.instructions.isNotBlank()) append("\n### Project custom instructions\n").append(project.instructions.trim()).append('\n')
        var budget = MAX_PROMPT_CONTEXT
        project.files.forEach { f ->
            if (budget <= 0) return@forEach
            val text = f.content.take(budget)
            budget -= text.length
            append("\n### Project context file: ").append(f.name).append('\n').append(text).append('\n')
        }
        if (project.memory.isNotBlank()) append("\n### Project memory\n").append(project.memory.trim()).append('\n')
    }

    private fun save(projects: List<Project>) {
        val array = JSONArray()
        projects.forEach { array.put(toJson(it)) }
        prefs.edit().putString(KEY_PROJECTS, array.toString()).apply()
    }

    private fun toJson(p: Project) = JSONObject()
        .put("id", p.id).put("name", p.name).put("description", p.description).put("instructions", p.instructions)
        .put("memory", p.memory).put("useAccountMemory", p.useAccountMemory).put("autoMemory", p.autoMemory).put("memoryUpdatedAt", p.memoryUpdatedAt).put("pinned", p.pinned).put("archived", p.archived)
        .put("createdAt", p.createdAt).put("updatedAt", p.updatedAt)
        .put("files", JSONArray().also { arr ->
            p.files.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("content", it.content).put("addedAt", it.addedAt)) }
        })

    private fun parse(o: JSONObject): Project {
        val filesJson = o.optJSONArray("files") ?: JSONArray()
        return Project(
            id = o.getString("id"), name = o.optString("name"), description = o.optString("description"),
            instructions = o.optString("instructions"), memory = o.optString("memory"),
            useAccountMemory = o.optBoolean("useAccountMemory", true), autoMemory = o.optBoolean("autoMemory", true), memoryUpdatedAt = o.optLong("memoryUpdatedAt"), pinned = o.optBoolean("pinned"), archived = o.optBoolean("archived"),
            files = (0 until filesJson.length()).map { i ->
                val f = filesJson.getJSONObject(i)
                ProjectFile(f.getString("id"), f.optString("name"), f.optString("content"), f.optLong("addedAt"))
            },
            createdAt = o.optLong("createdAt"), updatedAt = o.optLong("updatedAt")
        )
    }

    companion object {
        private const val KEY_PROJECTS = "projects"
        private const val KEY_LINKS = "links"
        private const val KEY_PINNED_CHATS = "pinned_chats"
        const val MAX_FILE_CHARS = 400_000
        const val MAX_PROMPT_CONTEXT = 60_000
    }
}
