package com.cndrih.oreshnik.skills

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** User-owned skills. The 10,000-entry professional catalogue is generated separately and is not copied into preferences. */
data class SkillRepairResult(
    val savedSkills: Int,
    val repairedEntries: Int,
    val skippedEntries: Int,
    val backupPath: String?,
    val error: String? = null
)

class SkillStore(context: Context) {
    private val app = context.applicationContext
    private val prefs = context.getSharedPreferences("agent_skills", Context.MODE_PRIVATE)

    fun list(): List<AgentSkill> = runCatching {
        val array = JSONArray(prefs.getString(KEY_SKILLS, "[]"))
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            AgentSkill(
                id = item.getString("id"),
                name = item.getString("name"),
                description = item.optString("description"),
                instructions = item.optString("instructions"),
                enabled = item.optBoolean("enabled", true),
                updatedAt = item.optLong("updatedAt"),
                category = item.optString("category", "Custom"),
                originatingTaskId = item.optString("originatingTaskId").takeIf { it.isNotBlank() && it != "null" }
            )
        }
    }.getOrDefault(emptyList())

    /**
     * Validate and conservatively recover malformed entries. The raw preference payload is
     * backed up before any mutation; an invalid top-level JSON document is never overwritten.
     */
    fun repairStorage(): SkillRepairResult {
        val raw = prefs.getString(KEY_SKILLS, "[]").orEmpty()
        val array = runCatching { JSONArray(raw) }.getOrElse { error ->
            val backup = backupRawPayload(raw)
            return SkillRepairResult(
                savedSkills = 0,
                repairedEntries = 0,
                skippedEntries = 0,
                backupPath = backup,
                error = "The saved skills document is malformed and was preserved unchanged. Backup: $backup. " + (error.message ?: "Invalid JSON")
            )
        }
        val recovered = mutableListOf<AgentSkill>()
        val seenIds = mutableSetOf<String>()
        var skipped = 0
        var repaired = 0
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
            if (item == null) {
                skipped++
                continue
            }
            val name = item.optString("name").trim()
            val instructions = item.optString("instructions")
            if (name.isBlank()) {
                skipped++
                continue
            }
            var id = item.optString("id").trim()
            if (id.isBlank() || id in seenIds) {
                id = UUID.randomUUID().toString()
                repaired++
            }
            seenIds += id
            val skill = AgentSkill(
                id = id,
                name = name,
                description = item.optString("description"),
                instructions = instructions,
                enabled = item.optBoolean("enabled", true),
                updatedAt = item.optLong("updatedAt", System.currentTimeMillis()),
                category = item.optString("category", "Custom").ifBlank { "Custom" }
            )
            recovered += skill
        }
        val changed = skipped > 0 || repaired > 0 || recovered.size != array.length()
        if (!changed) return SkillRepairResult(recovered.size, 0, 0, null)
        val backup = backupRawPayload(raw)
        if (backup == null) {
            return SkillRepairResult(
                savedSkills = list().size,
                repairedEntries = 0,
                skippedEntries = 0,
                backupPath = null,
                error = "The skill library was not changed because a safety backup could not be created."
            )
        }
        return try {
            persist(recovered)
            SkillRepairResult(recovered.size, repaired, skipped, backup)
        } catch (error: Exception) {
            SkillRepairResult(
                savedSkills = list().size,
                repairedEntries = 0,
                skippedEntries = 0,
                backupPath = backup,
                error = "Recovered skills could not be written; the original payload remains available in backup $backup. " + (error.message ?: "Storage error")
            )
        }
    }

    private fun backupRawPayload(raw: String): String? = runCatching {
        val directory = File(app.filesDir, "backups/skill-repair").apply { mkdirs() }
        val backup = File(directory, "skills-before-repair-${System.currentTimeMillis()}.json")
        backup.writeText(raw)
        backup.absolutePath
    }.getOrNull()

    fun save(skill: AgentSkill) {
        val items = list().filterNot { it.id == skill.id } + skill.copy(updatedAt = System.currentTimeMillis())
        persist(items)
    }

    fun addAll(skills: List<AgentSkill>): Pair<Int, Int> {
        val current = list().associateBy { it.id }.toMutableMap()
        var added = 0
        var updated = 0
        skills.forEach { incoming ->
            val id = incoming.id.ifBlank { UUID.randomUUID().toString() }
            if (current.containsKey(id)) updated++ else added++
            current[id] = incoming.copy(id = id, updatedAt = System.currentTimeMillis())
        }
        require(current.size <= MAX_SKILLS) { "Skill library is limited to $MAX_SKILLS saved skills" }
        persist(current.values.toList())
        return added to updated
    }

    fun delete(id: String) = persist(list().filterNot { it.id == id })

    fun setEnabled(id: String, enabled: Boolean) {
        persist(list().map { if (it.id == id) it.copy(enabled = enabled, updatedAt = System.currentTimeMillis()) else it })
    }

    /** Apply the Skills & memory screen's global enable/disable control atomically. */
    fun setAllEnabled(enabled: Boolean) {
        persist(list().map { skill ->
            if (skill.enabled == enabled) skill else skill.copy(
                enabled = enabled,
                updatedAt = System.currentTimeMillis()
            )
        })
    }

    /** Skills visible to the current task's management tool. */
    fun taskScoped(taskId: String, allowedIds: Set<String>): List<AgentSkill> {
        require(taskId.isNotBlank()) { "Skill management is unavailable outside a persisted task." }
        return list().filter { it.originatingTaskId == taskId || it.id in allowedIds }
    }

    /** Enforce task ownership at the persistence boundary. */
    fun saveFromTask(skill: AgentSkill, taskId: String, allowedIds: Set<String>): AgentSkill {
        require(taskId.isNotBlank()) { "Skill changes require an active task." }
        val existing = list().firstOrNull { it.id == skill.id }
        require(existing == null || existing.originatingTaskId == taskId || existing.id in allowedIds) {
            "This skill is outside the current task's permitted scope."
        }
        val saved = skill.copy(
            originatingTaskId = existing?.originatingTaskId ?: taskId,
            updatedAt = System.currentTimeMillis()
        )
        save(saved)
        return saved
    }

    fun deleteFromTask(id: String, taskId: String, allowedIds: Set<String>) {
        require(taskId.isNotBlank()) { "Skill changes require an active task." }
        val existing = list().firstOrNull { it.id == id } ?: return
        require(existing.originatingTaskId == taskId || existing.id in allowedIds) {
            "This skill is outside the current task's permitted scope."
        }
        delete(id)
    }

    fun enabledInstructions(): List<String> = list().filter { it.enabled && it.instructions.isNotBlank() }
        .map { "## ${it.name}\n${it.instructions}" }

    fun exportCsv(): String = SkillCsvCodec.encode(list())

    fun importCsv(csv: String): Pair<Int, Int> = addAll(SkillCsvCodec.decode(csv))

    private fun persist(skills: List<AgentSkill>) {
        require(skills.size <= MAX_SKILLS) { "Skill library is limited to $MAX_SKILLS saved skills" }
        val totalChars = skills.sumOf { it.id.length + it.name.length + it.description.length + it.instructions.length + it.category.length }
        require(totalChars <= MAX_TOTAL_CHARS) { "Saved skill content exceeds the 3.5 MB storage limit" }
        val array = JSONArray()
        skills.forEach { skill ->
            array.put(JSONObject()
                .put("id", skill.id)
                .put("name", skill.name)
                .put("description", skill.description)
                .put("instructions", skill.instructions)
                .put("enabled", skill.enabled)
                .put("updatedAt", skill.updatedAt)
                .put("category", skill.category)
                .put("originatingTaskId", skill.originatingTaskId ?: JSONObject.NULL))
        }
        check(prefs.edit().putString(KEY_SKILLS, array.toString()).commit()) { "Unable to persist skill library" }
    }

    companion object {
        private const val KEY_SKILLS = "skills_json"
        const val MAX_SKILLS = 10_000
        private const val MAX_TOTAL_CHARS = 3_500_000
    }
}
