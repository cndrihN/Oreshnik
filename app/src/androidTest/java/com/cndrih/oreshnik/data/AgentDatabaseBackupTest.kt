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
import java.security.MessageDigest
import com.cndrih.oreshnik.mcp.McpProfileStore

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
            listOf(
                ConversationMessageEntity(sessionId = "session-1", position = 0,
                    role = "user", content = "Persist this", createdAt = 30L),
                ConversationMessageEntity(sessionId = "session-1", position = 1,
                    role = "assistant", content = "A normal assistant reply", createdAt = 31L)
            )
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
        assertEquals(2, report.messages)
        assertEquals(1, report.taskRuns)
        val restoredMessages = database.dataDao().messagesForSession("session-1")
        assertEquals("Persist this", restoredMessages[0].content)
        assertEquals("assistant", restoredMessages[1].role)
        assertEquals("task-1", database.dataDao().taskRuns(10).single().id)
    }


    @Test
    fun restoreRejectsSystemAndToolRolesBeforeReplacingDatabaseData() = runBlocking {
        val sessionPayload = JSONObject()
            .put("id", "untrusted-session")
            .put("messages", org.json.JSONArray())
            .toString()
        for (role in listOf("system", "tool")) {
            val data = JSONObject()
                .put("sessions", org.json.JSONArray().put(
                    JSONObject()
                        .put("id", "untrusted-session")
                        .put("title", "Untrusted import")
                        .put("agentId", "assistant")
                        .put("createdAt", 1L)
                        .put("updatedAt", 1L)
                        .put("payloadJson", sessionPayload)
                ))
                .put("tasks", org.json.JSONArray())
                .put("messages", org.json.JSONArray().put(
                    JSONObject()
                        .put("sessionId", "untrusted-session")
                        .put("position", 0)
                        .put("role", role)
                        .put("content", "untrusted prompt content")
                        .put("createdAt", 2L)
                ))

            try {
                backup.restoreJson(signedBackup(data))
                fail("Restore must reject the $role role")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("Invalid message role"))
            }
            assertEquals(0, database.dataDao().messageCount())
            assertTrue(database.dataDao().sessions().isEmpty())
        }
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
    fun restoreDisablesMcpProfilesAndRequiresApprovalRegardlessOfBackupFlags() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("mcp_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        val data = JSONObject()
            .put("sessions", org.json.JSONArray())
            .put("tasks", org.json.JSONArray())
            .put("messages", org.json.JSONArray())
            .put("providerProfiles", org.json.JSONArray())
            .put("activeProviderId", "")
            .put("mcpProfiles", org.json.JSONArray().put(
                JSONObject()
                    .put("id", "untrusted-server")
                    .put("name", "Untrusted server")
                    .put("endpoint", "https://example.com/mcp")
                    .put("transport", "streamable_http")
                    .put("enabled", true)
                    .put("requiresApproval", false)
                    .put("protocolVersion", "2025-03-26")
            ))
        val backupWithContext = AgentDatabaseBackup(database, mirror, context, null)

        backupWithContext.restoreJson(signedBackup(data))

        val restored = McpProfileStore(context).list().single()
        assertEquals("untrusted-server", restored.id)
        assertEquals(false, restored.enabled)
        assertEquals(true, restored.requiresApproval)
    }

    @Test
    fun changedExistingProviderEndpointRequiresConfirmationBeforeRestore() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("provider_profiles_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val profiles = ProviderProfileStore(context)
        profiles.save(ProviderProfile("same-id", "Existing provider", "https://old.example/v1", "model-a"))
        val existingSession = ConversationSessionEntity(
            "kept-session", "Keep this conversation", "assistant", 1L, 1L,
            JSONObject().put("id", "kept-session").put("messages", org.json.JSONArray()).toString()
        )
        database.dataDao().putSessions(listOf(existingSession))
        val data = JSONObject()
            .put("sessions", org.json.JSONArray())
            .put("tasks", org.json.JSONArray())
            .put("messages", org.json.JSONArray())
            .put("providerProfiles", org.json.JSONArray().put(
                JSONObject().put("id", "same-id").put("name", "Existing provider")
                    .put("baseUrl", "https://new.example/v1").put("model", "model-b")
            ))
            .put("activeProviderId", "same-id")
            .put("mcpProfiles", org.json.JSONArray())
        val backupWithContext = AgentDatabaseBackup(database, mirror, context, null)

        try {
            backupWithContext.restoreJson(signedBackup(data))
            fail("A changed destination for an existing credential-bearing profile must require confirmation")
        } catch (expected: BackupProfileEndpointChangesRequireConfirmation) {
            assertTrue(expected.changes.any { it.contains("Provider profile ID same-id") })
        }

        assertEquals("https://old.example/v1", profiles.list().single().baseUrl)
        assertEquals("kept-session", database.dataDao().sessions().single().id)
    }

    private fun signedBackup(data: JSONObject): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(data.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return JSONObject()
            .put("format", AgentDatabaseBackup.FORMAT)
            .put("version", AgentDatabaseBackup.VERSION)
            .put("createdAt", 1L)
            .put("sha256", digest)
            .put("data", data)
            .toString()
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
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(3, migrated.openHelper.readableDatabase.version)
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
