package com.cndrih.oreshnik.data

import android.content.Context
import androidx.room.Room
import androidx.room.Database
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.OnConflictStrategy
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject

@RunWith(AndroidJUnit4::class)
class AgentDatabaseBackupTest {
    private lateinit var database: AgentDatabase
    private lateinit var mirror: RoomStoreMirror
    private lateinit var backup: AgentDatabaseBackup

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        mirror = RoomStoreMirror(database)
        backup = AgentDatabaseBackup(database, mirror)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun backupRoundTripRestoresSessionsMessagesAndTaskHistory() = runBlocking {
        val session = ConversationSessionEntity(
            id = "session-1",
            title = "Backup test",
            agentId = "assistant",
            createdAt = 10L,
            updatedAt = 20L,
            payloadJson = JSONObject()
                .put("id", "session-1")
                .put("title", "Backup test")
                .put("agentId", "assistant")
                .put("createdAt", 10L)
                .put("updatedAt", 20L)
                .put("messages", org.json.JSONArray())
                .toString()
        )
        database.dataDao().putSessions(listOf(session))
        database.dataDao().putMessages(
            listOf(ConversationMessageEntity(sessionId = "session-1", position = 0,
                role = "user", content = "Persist this", createdAt = 30L))
        )
        val taskPayload = JSONObject()
            .put("id", "task-1").put("prompt", "Test task")
            .put("agentName", "Agent").put("model", "model-a")
            .put("status", "completed").put("startedAt", 40L)
            .put("finishedAt", 50L).put("detail", "Done")
            .put("events", org.json.JSONArray()).toString()
        database.dataDao().putTasks(listOf(TaskRunEntity("task-1", "completed", 40L, 50L, taskPayload)))

        val exported = backup.exportJson()
        database.withTransaction {
            database.dataDao().deleteAllSessions()
            database.dataDao().deleteAllTasks()
        }
        val report = backup.restoreJson(exported)

        assertEquals(1, report.conversations)
        assertEquals(1, report.messages)
        assertEquals(1, report.taskRuns)
        assertEquals("Persist this", database.dataDao().messagesForSession("session-1").single().content)
        assertEquals("task-1", database.dataDao().taskRuns(10).single().id)
    }

    @Test
    fun invalidDigestDoesNotReplaceExistingData() = runBlocking {
        val payload = JSONObject()
            .put("id", "kept-session")
            .put("title", "Keep me")
            .put("agentId", "assistant")
            .put("messages", org.json.JSONArray())
            .toString()
        database.dataDao().putSessions(
            listOf(ConversationSessionEntity("kept-session", "Keep me", "assistant", 1L, 1L, payload))
        )
        val invalid = JSONObject()
            .put("format", AgentDatabaseBackup.FORMAT)
            .put("version", AgentDatabaseBackup.VERSION)
            .put("createdAt", 1L)
            .put("sha256", "invalid")
            .put("data", JSONObject().put("sessions", org.json.JSONArray())
                .put("tasks", org.json.JSONArray()).put("messages", org.json.JSONArray()))
            .toString()

        try {
            backup.restoreJson(invalid)
            fail("Restore should reject an invalid digest")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("integrity"))
        }
        assertEquals("kept-session", database.dataDao().sessions().single().id)
    }

    @Test
    fun versionOneDatabaseMigratesToNormalizedMessageSchema() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "room-migration-test.db"
        context.deleteDatabase(name)
        val legacy = Room.databaseBuilder(context, LegacyV1TestDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        legacy.openHelper.writableDatabase
        val oldPayload = JSONObject().put("id", "pre-migration-session")
            .put("messages", org.json.JSONArray()).toString()
        legacy.legacyDao().insertSession(
            ConversationSessionEntity("pre-migration-session", "Before migration", "assistant", 1L, 2L, oldPayload)
        )
        legacy.close()

        val migrated = Room.databaseBuilder(context, AgentDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(2, migrated.openHelper.readableDatabase.version)
            assertEquals(0, migrated.dataDao().messageCount())
            assertEquals("pre-migration-session", migrated.dataDao().sessions().single().id)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }
    @Test
    fun deletingSessionCascadesToNormalizedMessages() = runBlocking {
        val payload = JSONObject().put("id", "cascade-session").put("messages", org.json.JSONArray()).toString()
        database.dataDao().putSessions(
            listOf(ConversationSessionEntity("cascade-session", "Cascade", "", 1L, 1L, payload))
        )
        database.dataDao().putMessages(
            listOf(ConversationMessageEntity(sessionId = "cascade-session", position = 0,
                role = "user", content = "Remove me", createdAt = 2L))
        )

        database.dataDao().deleteAllSessions()

        assertEquals(0, database.dataDao().messageCount())
    }
}


@Database(
    entities = [ConversationSessionEntity::class, TaskRunEntity::class, MigrationStateEntity::class],
    version = 1,
    exportSchema = false
)
abstract class LegacyV1TestDatabase : RoomDatabase() {
    abstract fun legacyDao(): LegacyV1Dao
}

@Dao
interface LegacyV1Dao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertSession(session: ConversationSessionEntity)

    @Query("SELECT * FROM conversation_sessions")
    fun sessions(): List<ConversationSessionEntity>
}
