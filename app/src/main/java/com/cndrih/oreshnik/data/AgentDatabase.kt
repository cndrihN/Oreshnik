package com.cndrih.oreshnik.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Durable structured store. Session/task payloads remain available for compatibility while
 * messages are also normalized for efficient paging and future search.
 */
@Entity(tableName = "conversation_sessions", indices = [Index(value = ["updatedAt"])])
data class ConversationSessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val agentId: String,
    val createdAt: Long,
    val updatedAt: Long,
    val payloadJson: String
)

@Entity(
    tableName = "conversation_messages",
    foreignKeys = [ForeignKey(
        entity = ConversationSessionEntity::class,
        parentColumns = ["id"],
        childColumns = ["sessionId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index(value = ["sessionId", "position"], unique = true)]
)
data class ConversationMessageEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val sessionId: String,
    val position: Int,
    val role: String,
    val content: String,
    val createdAt: Long
)

@Entity(tableName = "task_runs", indices = [Index(value = ["startedAt"]), Index(value = ["status"])])
data class TaskRunEntity(
    @PrimaryKey val id: String,
    val status: String,
    val startedAt: Long,
    val finishedAt: Long,
    val payloadJson: String
)

@Entity(tableName = "migration_state")
data class MigrationStateEntity(
    @PrimaryKey val key: String,
    val completedAt: Long
)

@Dao
interface AgentDataDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putSessions(items: List<ConversationSessionEntity>)

    @Query("DELETE FROM conversation_sessions")
    suspend fun deleteAllSessions()

    /** Update a metadata row in place; REPLACE would cascade-delete normalized child messages. */
    @Query("UPDATE conversation_sessions SET payloadJson = :payloadJson WHERE id = :sessionId")
    suspend fun updateSessionPayload(sessionId: String, payloadJson: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMessages(items: List<ConversationMessageEntity>)

    @Query("DELETE FROM conversation_messages")
    suspend fun deleteAllMessages()

    @Query("DELETE FROM conversation_messages WHERE sessionId = :sessionId")
    suspend fun deleteMessagesForSession(sessionId: String)

    @Query("SELECT * FROM conversation_messages WHERE sessionId = :sessionId ORDER BY position ASC, rowId ASC")
    suspend fun messagesForSession(sessionId: String): List<ConversationMessageEntity>

    @Query("SELECT * FROM conversation_messages WHERE sessionId IN (:sessionIds) ORDER BY sessionId ASC, position ASC, rowId ASC")
    suspend fun messagesForSessions(sessionIds: List<String>): List<ConversationMessageEntity>

    @Query("SELECT * FROM conversation_messages ORDER BY sessionId ASC, position ASC, rowId ASC")
    suspend fun allMessages(): List<ConversationMessageEntity>

    @Query("SELECT COUNT(*) FROM conversation_messages")
    suspend fun messageCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putTasks(items: List<TaskRunEntity>)

    @Query("DELETE FROM task_runs")
    suspend fun deleteAllTasks()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMigrationState(state: MigrationStateEntity)

    @Query("SELECT * FROM migration_state WHERE `key` = :key LIMIT 1")
    suspend fun migrationState(key: String): MigrationStateEntity?

    @Query("SELECT * FROM conversation_sessions ORDER BY updatedAt DESC")
    suspend fun sessions(): List<ConversationSessionEntity>

    @Query("SELECT * FROM task_runs WHERE id = :id LIMIT 1")
    suspend fun taskRun(id: String): TaskRunEntity?

    @Query("DELETE FROM task_runs WHERE status != 'running'")
    suspend fun deleteFinishedTaskRuns()

    @Query("SELECT * FROM task_runs ORDER BY startedAt DESC LIMIT :limit")
    suspend fun taskRuns(limit: Int = 50): List<TaskRunEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM migration_state WHERE `key` = 'shared_preferences_json_v1')")
    suspend fun hasLegacyImport(): Boolean

    @Query("SELECT COUNT(*) FROM conversation_sessions")
    suspend fun sessionCount(): Int

    @Query("SELECT COUNT(*) FROM task_runs")
    suspend fun taskRunCount(): Int
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(database: SupportSQLiteDatabase) {
        // Older Room mirror writes could leave duplicate rows at the same logical message position.
        database.execSQL(
            """DELETE FROM conversation_messages
               WHERE rowId NOT IN (
                   SELECT MIN(rowId) FROM conversation_messages
                   GROUP BY sessionId, position
               )"""
        )
        database.execSQL("DROP INDEX IF EXISTS index_conversation_messages_sessionId_position")
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS index_conversation_messages_sessionId_position " +
                "ON conversation_messages(sessionId, position)"
        )
    }
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """CREATE TABLE IF NOT EXISTS conversation_messages (
                rowId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                sessionId TEXT NOT NULL,
                position INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                createdAt INTEGER NOT NULL,
                FOREIGN KEY(sessionId) REFERENCES conversation_sessions(id)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )"""
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS index_conversation_messages_sessionId_position " +
                "ON conversation_messages(sessionId, position)"
        )
    }
}

@Database(
    entities = [
        ConversationSessionEntity::class,
        ConversationMessageEntity::class,
        TaskRunEntity::class,
        MigrationStateEntity::class
    ],
    version = 3,
    exportSchema = true
)
abstract class AgentDatabase : RoomDatabase() {
    abstract fun dataDao(): AgentDataDao
}
