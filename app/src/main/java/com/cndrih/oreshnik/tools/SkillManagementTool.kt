package com.cndrih.oreshnik.tools

import com.cndrih.oreshnik.agents.AgentProfileStore
import com.cndrih.oreshnik.skills.AgentSkill
import com.cndrih.oreshnik.skills.SkillStore
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Task-scoped skill CRUD. The agent cannot supply or override the current task identity.
 */
class SkillManagementTool(
    private val skills: SkillStore,
    private val agents: AgentProfileStore
) : AgentTool {
    override val descriptor = ToolDescriptor(
        id = "skill_manager",
        name = "Task-scoped skill manager",
        description = "Manage reusable skills for this task. Use action=list to discover available task/agent skills, get to read one, save to create or replace a skill, update with skill_id to revise an existing skill, and delete to remove an in-scope skill. A created or updated skill is persisted and attached to the active agent only after Oreshnik independently verifies the task result. Skills outside the user's active-agent/task scope are never exposed.",
        permissionLabel = "Manage task-scoped skills"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val taskId = request.taskId?.takeIf { it.isNotBlank() }
            ?: return ToolResult(false, "Skill CRUD is available only inside a persisted user task.", "task_scope_missing")
        val args = request.arguments
        val allowed = request.allowedSkillIds
        return runCatching {
            val scoped = skills.taskScoped(taskId, allowed)
            when (args["action"]?.lowercase()) {
                "list" -> ToolResult(true, JSONArray().also { array -> scoped.forEach { array.put(toJson(it)) } }.toString())
                "get" -> {
                    val id = args["skill_id"]?.trim().orEmpty()
                    val skill = scoped.firstOrNull { it.id == id }
                        ?: return ToolResult(false, "Skill not found in this task's permitted scope.", "skill_out_of_scope")
                    ToolResult(true, toJson(skill).toString())
                }
                "save", "update" -> {
                    require(request.verificationPassed) {
                        "A skill can only be saved after Oreshnik has independently verified the task result."
                    }
                    val name = args["name"]?.trim().orEmpty()
                    val instructions = args["instructions"]?.trim().orEmpty()
                    require(name.isNotBlank() && name.length <= 100) { "A skill name of 1–100 characters is required." }
                    require(instructions.isNotBlank() && instructions.length <= 12_000) { "Skill instructions are required and must be 12,000 characters or fewer." }
                    val requestedId = args["skill_id"]?.trim().orEmpty()
                    if (args["action"]?.equals("update", ignoreCase = true) == true) {
                        require(requestedId.isNotBlank()) { "skill_id is required when updating an existing skill." }
                    }
                    val existing = if (requestedId.isNotBlank()) {
                        scoped.firstOrNull { it.id == requestedId }
                            ?: return ToolResult(false, "That skill is outside this task's permitted scope.", "skill_out_of_scope")
                    } else {
                        scoped.firstOrNull { it.name.equals(name, true) }
                    }
                    val skill = AgentSkill(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        name = name,
                        description = args["description"]?.trim().orEmpty().take(500),
                        instructions = instructions,
                        enabled = existing?.enabled ?: true,
                        category = args["category"]?.trim().orEmpty().ifBlank { "Task-derived" }.take(60),
                        originatingTaskId = existing?.originatingTaskId ?: taskId
                    )
                    val saved = skills.saveFromTask(skill, taskId, allowed)
                    val active = agents.active()
                    if (saved.id !in active.skillIds) agents.save(active.copy(skillIds = active.skillIds + saved.id))
                    ToolResult(true, "Saved verified skill '${saved.name}' and attached it to the active agent.\n" + toJson(saved))
                }
                "delete" -> {
                    val id = args["skill_id"]?.trim().orEmpty()
                    require(id.isNotBlank()) { "skill_id is required for delete." }
                    val skill = scoped.firstOrNull { it.id == id }
                        ?: return ToolResult(false, "That skill is outside this task's permitted scope.", "skill_out_of_scope")
                    skills.deleteFromTask(id, taskId, allowed)
                    val active = agents.active()
                    if (id in active.skillIds) agents.save(active.copy(skillIds = active.skillIds - id))
                    ToolResult(true, "Deleted task-scoped skill '${skill.name}'.")
                }
                else -> ToolResult(false, "Unsupported action. Use list, get, save, update or delete.", "invalid_action")
            }
        }.getOrElse { error ->
            ToolResult(false, error.message ?: "Skill operation failed.", "validation_failed")
        }
    }

    private fun toJson(skill: AgentSkill) = JSONObject()
        .put("id", skill.id)
        .put("name", skill.name)
        .put("description", skill.description)
        .put("instructions", skill.instructions)
        .put("enabled", skill.enabled)
        .put("category", skill.category)
}
