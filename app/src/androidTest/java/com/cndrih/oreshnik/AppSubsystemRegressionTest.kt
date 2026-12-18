package com.cndrih.oreshnik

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AppSubsystemRegressionTest {
    @Test
    fun projectsSessionsAgentsSkillsMemoryAndArtifactsRoundTrip() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val app = context.applicationContext as OreshnikApplication
        val agents = AgentProfileStore(context)
        val sessions = app.conversationSessionStore
        val projects = ProjectStore(context)
        val skills = SkillStore(context)
        val memories = AgentMemoryStore(context)
        val artifacts = ArtifactStore(context)

        val previousAgent = agents.active()
        val previousActiveSession = sessions.activeId() ?: sessions.activeFromRoom()?.id
        val suffix = UUID.randomUUID().toString()
        val agentId = "ci-agent-$suffix"
        val agent = previousAgent.copy(
            id = agentId,
            name = "CI regression agent",
            description = "Temporary device regression profile",
            model = previousAgent.model,
            skillIds = emptySet()
        )
        var projectId: String? = null
        var firstSessionId: String? = null
        var secondSessionId: String? = null
        var importedSessionId: String? = null
        var savedSkillId: String? = null
        var taskSkillId: String? = null
        var artifactId: String? = null
        var memoryWritten = false
        val previousAgentMemory = memories.read(previousAgent.id)

        try {
            agents.save(agent)
            agents.setActive(agentId)
            assertEquals(agentId, agents.active().id)
            assertEquals(agentId, agents.get(agentId)?.id)
            agents.save(agent.copy(description = "Updated regression profile"))
            assertEquals("Updated regression profile", agents.get(agentId)?.description)

            val project = projects.create("CI workspace $suffix", "Project-store end-to-end fixture")
            projectId = project.id
            projects.update(project.id) {
                it.copy(instructions = "Keep each session isolated.", memory = "PROJECT_MEMORY_MARKER",
                    pinned = true, archived = false)
            }
            projects.addFile(project.id, "context-$suffix.md", "PROJECT_FILE_MARKER")
            val file = projects.get(project.id)!!.files.single()
            projects.updateFile(project.id, file.id, "context-updated.md", "PROJECT_FILE_UPDATED")
            val updatedProject = projects.get(project.id)!!
            assertEquals("context-updated.md", updatedProject.files.single().name)
            assertTrue(updatedProject.pinned)
            assertTrue(projects.promptFor(updatedProject).contains("PROJECT_FILE_UPDATED"))
            assertTrue(projects.promptFor(updatedProject).contains("PROJECT_MEMORY_MARKER"))
            projects.update(project.id) { it.copy(archived = true) }
            assertTrue(projects.get(project.id)!!.archived)

            val first = sessions.createInRoom(agentId)
            firstSessionId = first.id
            val second = sessions.createInRoom(agentId)
            secondSessionId = second.id
            assertNotEquals(first.id, second.id)

            val firstTranscript = listOf(
                ChatMessage("user", "SESSION_A_USER_$suffix", 1_800_000_000_001L),
                ChatMessage("assistant", "SESSION_A_ASSISTANT_$suffix", 1_800_000_000_002L)
            )
            val secondTranscript = listOf(
                ChatMessage("user", "SESSION_B_USER_$suffix", 1_800_000_000_003L),
                ChatMessage("assistant", "SESSION_B_ASSISTANT_$suffix", 1_800_000_000_004L)
            )

            // These writes are intentionally concurrent. The Room store must preserve both
            // transcripts under their explicit session IDs rather than saving into the active chat.
            coroutineScope {
                val saveA = async(Dispatchers.IO) { sessions.saveInRoom(first.id, firstTranscript, agentId) }
                val saveB = async(Dispatchers.IO) { sessions.saveInRoom(second.id, secondTranscript, agentId) }
                assertTrue("Session A did not persist.", saveA.await())
                assertTrue("Session B did not persist.", saveB.await())
            }
            val storedA = sessions.findFromRoom(first.id) ?: error("Session A missing after save.")
            val storedB = sessions.findFromRoom(second.id) ?: error("Session B missing after save.")
            assertTrue(storedA.messages.any { it.content == "SESSION_A_USER_$suffix" })
            assertFalse(storedA.messages.any { it.content == "SESSION_B_USER_$suffix" })
            assertTrue(storedB.messages.any { it.content == "SESSION_B_USER_$suffix" })
            assertFalse(storedB.messages.any { it.content == "SESSION_A_USER_$suffix" })

            projects.link(first.id, project.id)
            projects.link(second.id, project.id)
            assertEquals(project.id, projects.projectOf(first.id))
            assertEquals(setOf(first.id, second.id), projects.sessionIds(project.id))
            assertTrue(projects.togglePinnedChat(first.id))
            assertTrue(first.id in projects.pinnedChats())
            assertFalse(projects.togglePinnedChat(first.id))
            assertFalse(first.id in projects.pinnedChats())

            sessions.renameInRoom(first.id, "Renamed session $suffix")
            assertEquals("Renamed session $suffix", sessions.findFromRoom(first.id)?.title)
            sessions.activateFromRoom(first.id)
            assertEquals(first.id, sessions.activeId())

            val imported = sessions.importSessionInRoom(
                "Imported session $suffix",
                agentId,
                listOf(ChatMessage("user", "IMPORTED_SESSION_$suffix", 1_800_000_000_005L))
            )
            importedSessionId = imported.id
            assertTrue(sessions.findFromRoom(imported.id)!!.messages.any { it.content == "IMPORTED_SESSION_$suffix" })
            val cleared = sessions.clearInRoom(imported.id)
            assertNotNull(cleared)
            assertTrue(sessions.findFromRoom(imported.id)!!.messages.isEmpty())
            assertEquals("New conversation", sessions.findFromRoom(imported.id)!!.title)

            val savedSkill = AgentSkill(
                id = "ci-skill-$suffix",
                name = "CI reusable skill",
                description = "Temporary skills-store fixture",
                instructions = "SKILL_INSTRUCTION_MARKER",
                category = "Testing"
            )
            savedSkillId = savedSkill.id
            skills.save(savedSkill)
            assertTrue(skills.list().any { it.id == savedSkill.id })
            skills.setEnabled(savedSkill.id, false)
            assertFalse(skills.list().first { it.id == savedSkill.id }.enabled)
            skills.setEnabled(savedSkill.id, true)
            assertTrue(skills.enabledInstructions().any { it.contains("SKILL_INSTRUCTION_MARKER") })

            val taskSkill = skills.saveFromTask(
                AgentSkill(
                    id = "ci-task-skill-$suffix",
                    name = "CI task-owned skill",
                    description = "Temporary task-owned skill",
                    instructions = "TASK_SKILL_MARKER"
                ),
                taskId = "ci-task-$suffix",
                allowedIds = emptySet()
            )
            taskSkillId = taskSkill.id
            assertEquals("ci-task-$suffix", skills.taskScoped("ci-task-$suffix", emptySet())
                .single { it.id == taskSkill.id }.originatingTaskId)
            assertTrue(runCatching {
                skills.deleteFromTask(taskSkill.id, "another-task-$suffix", emptySet())
            }.isFailure)

            memories.save(agentId, "AGENT_MEMORY_MARKER_$suffix")
            memoryWritten = true
            assertEquals("AGENT_MEMORY_MARKER_$suffix", memories.read(agentId))
            assertEquals(previousAgentMemory, memories.read(previousAgent.id))

            val html = """
                <!doctype html>
                <html><head><title>CI artifact $suffix</title></head>
                <body><h1>Artifact fixture</h1><p>CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_CONTENT_MARKER_</p></body></html>
            """.trimIndent()
            val artifact = artifacts.resolve(
                sourceKey = "ci-artifact:$suffix",
                rawLanguage = "html",
                source = html,
                sessionId = first.id,
                projectId = project.id,
                persist = true
            ) ?: error("HTML artifact was not classified.")
            artifactId = artifact.id
            assertEquals("CI artifact $suffix", artifact.title)
            assertEquals(artifact.id, artifacts.forSession(first.id).single { it.id == artifact.id }.id)
            artifacts.setPinned(artifact.id, true)
            assertTrue(ArtifactStore(context).get(artifact.id)!!.pinned)
            assertEquals("Updated CI artifact", artifacts.update(artifact.id) { it.copy(title = "Updated CI artifact") }?.title)
            assertEquals("Updated CI artifact", ArtifactStore(context).get(artifact.id)?.title)
            artifacts.delete(artifact.id)
            artifactId = null
            assertNull(artifacts.get(artifact.id))
            assertNull(artifacts.resolve(
                sourceKey = "ci-artifact:$suffix",
                rawLanguage = "html",
                source = html,
                sessionId = first.id,
                projectId = project.id,
                persist = true
            ))
        } finally {
            artifactId?.let { runCatching { artifacts.delete(it) } }
            savedSkillId?.let { runCatching { skills.delete(it) } }
            taskSkillId?.let { runCatching { skills.delete(it) } }
            if (memoryWritten) runCatching { memories.clear(agentId) }
            importedSessionId?.let { runCatching { sessions.deleteInRoom(it, previousAgent.id) } }
            firstSessionId?.let { runCatching { sessions.deleteInRoom(it, previousAgent.id) } }
            secondSessionId?.let { runCatching { sessions.deleteInRoom(it, previousAgent.id) } }
            projectId?.let { runCatching { projects.delete(it) } }
            runCatching { agents.delete(agentId) }
            runCatching {
                val available = sessions.listFromRoom().map { it.id }.toSet()
                if (previousActiveSession != null && previousActiveSession in available) {
                    sessions.activateFromRoom(previousActiveSession)
                }
            }
            runCatching {
                if (agents.get(previousAgent.id) != null) agents.setActive(previousAgent.id)
            }
        }
    }
}
