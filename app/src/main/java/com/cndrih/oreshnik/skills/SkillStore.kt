package com.cndrih.oreshnik.skills

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** User-owned skills. The 10,000-entry professional catalogue is generated separately and is not copied into preferences. */
class SkillStore(context: Context) {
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
                category = item.optString("category", "Custom")
            )
        }
    }.getOrDefault(emptyList())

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
                .put("category", skill.category))
        }
        check(prefs.edit().putString(KEY_SKILLS, array.toString()).commit()) { "Unable to persist skill library" }
    }

    companion object {
        private const val KEY_SKILLS = "skills_json"
        const val MAX_SKILLS = 10_000
        private const val MAX_TOTAL_CHARS = 3_500_000
    }
}
