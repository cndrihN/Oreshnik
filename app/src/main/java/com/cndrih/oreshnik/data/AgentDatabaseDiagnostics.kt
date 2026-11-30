package com.cndrih.oreshnik.data

import androidx.room.withTransaction

/** Read-only health report for the local Room database. */
class AgentDatabaseDiagnostics(private val database: AgentDatabase, private val mirror: RoomStoreMirror) {
    suspend fun inspect(): DatabaseHealthReport {
        mirror.flush()
        val dao = database.dataDao()
        val integrity = database.openHelper.readableDatabase.query("PRAGMA quick_check").use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else "No integrity result"
        }
        val sessions = dao.sessionCount()
        val messages = dao.messageCount()
        val tasks = dao.taskRunCount()
        val legacyImported = dao.hasLegacyImport()
        val foreignKeyErrors = database.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { cursor ->
            var count = 0
            while (cursor.moveToNext()) count++
            count
        }
        return DatabaseHealthReport(
            integrity = integrity,
            conversations = sessions,
            messages = messages,
            taskRuns = tasks,
            legacyImportComplete = legacyImported,
            foreignKeyViolations = foreignKeyErrors,
            schemaVersion = database.openHelper.readableDatabase.version
        )
    }
}

data class DatabaseHealthReport(
    val integrity: String,
    val conversations: Int,
    val messages: Int,
    val taskRuns: Int,
    val legacyImportComplete: Boolean,
    val foreignKeyViolations: Int,
    val schemaVersion: Int
) {
    val isHealthy: Boolean
        get() = integrity.equals("ok", ignoreCase = true) && foreignKeyViolations == 0
}
