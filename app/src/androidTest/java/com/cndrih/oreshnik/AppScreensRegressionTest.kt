package com.cndrih.oreshnik

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cndrih.oreshnik.agents.AgentProfile
import com.cndrih.oreshnik.agents.AgentProfileStore
import com.cndrih.oreshnik.artifacts.ArtifactStore
import com.cndrih.oreshnik.data.ChatMessage
import com.cndrih.oreshnik.projects.ProjectStore
import com.cndrih.oreshnik.skills.AgentMemoryStore
import com.cndrih.oreshnik.skills.AgentSkill
import com.cndrih.oreshnik.skills.SkillStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AppScreensRegressionTest {
    @Test
    fun projectsArtifactsAgentsSkillsMemoryAndRecentSessionsRenderTheirSavedContent() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val app = context.applicationContext as OreshnikApplication
        val agents = AgentProfileStore(context)
        val sessions = app.conversationSessionStore
        val projects = ProjectStore(context)
        val skills = SkillStore(context)
        val memories = AgentMemoryStore(context)
        val artifacts = ArtifactStore(context)

        val previousAgent = agents.active()
        val previousSessionId = sessions.activeId() ?: sessions.activeFromRoom()?.id
        val suffix = UUID.randomUUID().toString()
        val agentId = "ci-screen-agent-$suffix"
        val agent = previousAgent.copy(
            id = agentId,
            name = "Screen regression agent $suffix",
            description = "Visible from the Agents screen",
            skillIds = emptySet()
        )
        val project = projects.create("Screen regression project $suffix", "Visible from Projects")
        val session = sessions.createInRoom(agentId)
        val message = "RECENT_SESSION_MESSAGE_$suffix"
        val title = "Recent session $suffix"
        val skill = AgentSkill(
            id = "ci-screen-skill-$suffix",
            name = "Screen regression skill $suffix",
            description = "Visible in My skills",
            instructions = "Screen skill instructions $suffix",
            category = "Testing"
        )
        val html = """
            <!doctype html><html><head><title>Screen artifact $suffix</title></head>
            <body><h1>Screen artifact fixture</h1><p>ARTIFACT_CONTENT_ARTIFACT_CONTENT_ARTIFACT_CONTENT_ARTIFACT_CONTENT_ARTIFACT_CONTENT_ARTIFACT_CONTENT_ARTIFACT_CONTENT_ARTIFACT_CONTENT_ARTIFACT_CONTENT_ARTIFACT_CONTENT_</p></body></html>
        """.trimIndent()
        val artifact = artifacts.resolve(
            sourceKey = "ci-screen-artifact:$suffix",
            rawLanguage = "html",
            source = html,
            sessionId = session.id,
            projectId = project.id,
            persist = true
        ) ?: error("Could not create the screen regression artifact.")

        try {
            agents.save(agent.copy(skillIds = setOf(skill.id)))
            agents.setActive(agentId)
            sessions.saveInRoom(
                session.id,
                listOf(
                    ChatMessage("user", message, 1_810_000_000_001L),
                    ChatMessage("assistant", "Stored assistant reply $suffix", 1_810_000_000_002L)
                ),
                agentId
            )
            sessions.renameInRoom(session.id, title)
            projects.link(session.id, project.id)
            skills.save(skill)
            memories.save(agentId, "VISIBLE_AGENT_MEMORY_$suffix")

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.projects() }
                assertScreenContains(scenario, "Screen regression project $suffix", "Projects")

                scenario.onActivity { it.projectDetail(project.id) }
                assertScreenContains(scenario, "Screen regression project $suffix", "Project details")

                scenario.onActivity { it.artifacts() }
                assertScreenContains(scenario, "Screen artifact $suffix", "Artifacts")

                scenario.onActivity { it.agents() }
                assertScreenContains(scenario, "Screen regression agent $suffix", "Agents")

                scenario.onActivity { it.skills() }
                assertScreenContains(scenario, "Screen regression skill $suffix", "Skills")

                scenario.onActivity { it.memories() }
                assertScreenContains(scenario, "VISIBLE_AGENT_MEMORY_$suffix", "Agent memory")

                scenario.onActivity { it.sessions() }
                assertScreenContains(scenario, "Recent session $suffix", "Sessions")

                scenario.onActivity { it.openSession(session.id) }
                assertScreenContains(scenario, message, "Chat transcript")
            }
        } finally {
            runCatching { memories.clear(agentId) }
            runCatching { skills.delete(skill.id) }
            runCatching { artifacts.delete(artifact.id) }
            runCatching { sessions.deleteInRoom(session.id, previousAgent.id) }
            runCatching { projects.delete(project.id) }
            runCatching { agents.delete(agentId) }
            runCatching {
                val remaining = sessions.listFromRoom().map { it.id }.toSet()
                if (previousSessionId != null && previousSessionId in remaining) sessions.activateFromRoom(previousSessionId)
            }
            runCatching {
                if (agents.get(previousAgent.id) != null) agents.setActive(previousAgent.id)
            }
        }
    }

    private fun assertScreenContains(
        scenario: ActivityScenario<MainActivity>,
        expectedText: String,
        screenLabel: String,
        timeoutMs: Long = 8_000L
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var visible = false
        while (!visible && SystemClock.elapsedRealtime() < deadline) {
            scenario.onActivity { activity ->
                visible = collectText(activity.window.decorView).any { it.contains(expectedText) }
            }
            if (!visible) SystemClock.sleep(100L)
        }
        assertTrue("$screenLabel did not render expected content: $expectedText", visible)
    }

    private fun collectText(root: View): List<String> {
        val values = mutableListOf<String>()
        fun visit(view: View) {
            if (view is TextView) {
                val text = view.text?.toString()?.trim().orEmpty()
                if (text.isNotBlank()) values += text
                val hint = view.hint?.toString()?.trim().orEmpty()
                if (hint.isNotBlank()) values += hint
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return values
    }
}
