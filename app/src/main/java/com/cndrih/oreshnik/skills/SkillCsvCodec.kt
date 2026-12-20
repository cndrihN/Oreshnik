package com.cndrih.oreshnik.skills

import java.util.UUID

/** RFC 4180-compatible CSV codec for portable skill libraries. */
object SkillCsvCodec {
    const val MAX_CHARS = 20 * 1024 * 1024
    const val MAX_ROWS = 10_000
    private val header = listOf("id", "name", "description", "instructions", "category", "enabled", "updatedAt")

    fun encode(skills: List<AgentSkill>): String = buildString {
        appendHeader()
        skills.forEach { appendSkill(it) }
    }

    /** Export all built-ins a page at a time so the 10k catalogue is not materialized in memory. */
    fun encodeProfessionalCatalogue(): String = buildString {
        appendHeader()
        var offset = 0
        while (offset < ProfessionalSkillCatalog.SIZE) {
            val page = ProfessionalSkillCatalog.search(offset = offset, limit = 100)
            if (page.isEmpty()) break
            page.forEach { appendSkill(it) }
            offset += page.size
        }
    }

    private fun StringBuilder.appendHeader() {
        append(header.joinToString(",") { quote(it) }).append("\r\n")
    }

    private fun StringBuilder.appendSkill(skill: AgentSkill) {
        val row = listOf(skill.id, skill.name, skill.description, skill.instructions, skill.category,
            skill.enabled.toString(), skill.updatedAt.toString())
        append(row.joinToString(",") { quote(it) }).append("\r\n")
    }

    fun decode(csv: String): List<AgentSkill> {
        require(csv.length <= MAX_CHARS) { "CSV file exceeds the 20 MiB character limit" }
        val rows = parse(csv).filter { row -> row.any { it.isNotBlank() } }
        require(rows.isNotEmpty()) { "CSV file is empty" }
        val columns = rows.first().map { it.trim().removePrefix("\uFEFF").lowercase() }
        val required = listOf("name", "instructions")
        require(required.all { it in columns }) { "CSV must include name and instructions columns" }
        require(rows.size - 1 <= MAX_ROWS) { "CSV contains more than $MAX_ROWS skills" }
        val index = columns.withIndex().associate { it.value to it.index }
        fun cell(row: List<String>, key: String, default: String = ""): String =
            row.getOrNull(index[key] ?: -1) ?: default

        return rows.drop(1).mapIndexedNotNull { rowIndex, row ->
            val name = cell(row, "name").trim()
            val instructions = cell(row, "instructions")
            if (name.isBlank() && instructions.isBlank()) return@mapIndexedNotNull null
            require(name.isNotBlank()) { "Row ${rowIndex + 2}: skill name is required" }
            require(instructions.isNotBlank()) { "Row ${rowIndex + 2}: instructions are required" }
            require(instructions.length <= 24_000) { "Row ${rowIndex + 2}: instructions exceed 24,000 characters" }
            require(cell(row, "description").length <= 1000) { "Row ${rowIndex + 2}: description exceeds 1,000 characters" }
            AgentSkill(
                id = cell(row, "id").ifBlank { UUID.randomUUID().toString() },
                name = name.take(160),
                description = cell(row, "description").take(1000),
                instructions = instructions,
                enabled = cell(row, "enabled", "true").toBooleanStrictOrNull() ?: true,
                updatedAt = cell(row, "updatedat").toLongOrNull() ?: System.currentTimeMillis(),
                category = cell(row, "category").ifBlank { "Imported" }.take(80)
            )
        }
    }

    private fun quote(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""

    private fun parse(source: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            when {
                quoted && ch == '"' && i + 1 < source.length && source[i + 1] == '"' -> { cell.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                !quoted && ch == ',' -> { row.add(cell.toString()); cell.setLength(0) }
                !quoted && (ch == '\n' || ch == '\r') -> {
                    row.add(cell.toString()); cell.setLength(0)
                    rows.add(row); row = mutableListOf()
                    if (ch == '\r' && i + 1 < source.length && source[i + 1] == '\n') i++
                }
                else -> cell.append(ch)
            }
            i++
        }
        require(!quoted) { "CSV contains an unterminated quoted field" }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        return rows
    }
}
