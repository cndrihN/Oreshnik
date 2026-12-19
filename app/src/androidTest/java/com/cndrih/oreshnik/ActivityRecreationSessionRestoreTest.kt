package com.cndrih.oreshnik

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cndrih.oreshnik.agents.AgentProfileStore
import com.cndrih.oreshnik.data.ChatMessage
import com.cndrih.oreshnik.data.LegacyRoomMigration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ActivityRecreationSessionRestoreTest {
    @Test
    fun roomTranscriptAndProcessStoresSurviveMainActivityRecreation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val application = context.applicationContext as OreshnikApplication
        val sessionStore = application.conversationSessionStore
        val agentId = AgentProfileStore(context).active().id
        val marker = "activity-recreation-restore-" + UUID.randomUUID().toString()
        var sessionId: String? = null

        try {
            // MainActivity runs this one-time migration on startup. Complete it before
            // inserting the test session so that startup migration cannot race the test's
            // active-session pointer or replace the selected transcript.
            LegacyRoomMigration(context, application.agentDatabase).importLegacyData()
            val created = sessionStore.createInRoom(agentId)
            sessionId = created.id
            val transcript = listOf(
                ChatMessage("user", "Restore this saved conversation: $marker", System.currentTimeMillis()),
                ChatMessage("assistant", "Restored assistant reply: $marker", System.currentTimeMillis() + 1L)
            )
            assertTrue("The test transcript was not saved to Room.",
                sessionStore.saveInRoom(created.id, transcript, agentId))
            assertEquals(transcript, sessionStore.findFromRoom(created.id)?.messages)

            // MainActivity runs this startup path before restoring the active chat. It compacts
            // the legacy payload to metadata-only after confirming normalized child rows exist.
            // This regression catches REPLACE-triggered ON DELETE CASCADE data loss.
            assertTrue(
                "compactSessionPayloadsAndWait() returned false; the regression test did not exercise payload compaction.",
                application.roomStoreMirror.compactSessionPayloadsAndWait()
            )
            sessionStore.ensureInitializedInRoom(agentId, emptyList())
            assertEquals("Startup compaction deleted normalized transcript rows.",
                transcript, sessionStore.findFromRoom(created.id)?.messages)
            assertEquals("Active-session restoration lost the transcript after compaction.",
                transcript, sessionStore.activeFromRoom()?.messages)
            assertEquals(created.id, sessionStore.activeId())
            assertEquals(created.id, sessionStore.activateFromRoom(created.id).id)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertRestored(scenario, sessionStore, marker, "initial launch")
                scenario.recreate()
                assertRestored(scenario, sessionStore, marker, "Activity recreation")
            }
        } finally {
            sessionId?.let { id -> runCatching { sessionStore.deleteInRoom(id, agentId) } }
        }
    }

    private fun assertRestored(
        scenario: ActivityScenario<MainActivity>,
        expectedStore: com.cndrih.oreshnik.data.ConversationSessionStore,
        marker: String,
        phase: String
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.elapsedRealtime() + 60_000L
        var restored = false
        var details = ""
        while (!restored && SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val transcript = activity.messages
                val userMessage = transcript.any { it.role == "user" && it.content.contains(marker) }
                val assistantMessage = transcript.any { it.role == "assistant" && it.content.contains(marker) }
                restored = activity.chatScreenActive &&
                    activity.sessionStore === expectedStore &&
                    userMessage && assistantMessage
                details = "chatActive=${activity.chatScreenActive}, " +
                    "sharedStore=${activity.sessionStore === expectedStore}, " +
                    "messages=${transcript.size}, userMessage=$userMessage, assistantMessage=$assistantMessage"
            }
            if (!restored) SystemClock.sleep(250L)
        }
        assertTrue("Conversation transcript did not restore after $phase: $details", restored)
    }
}
