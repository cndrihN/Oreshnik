package com.cndrih.oreshnik.tools

import kotlinx.coroutines.delay
import com.cndrih.oreshnik.tools.AgentSubagentToolAccess
import com.cndrih.oreshnik.tools.ToolResult
import com.cndrih.oreshnik.data.SwarmLifecycleEventType
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.Collections

class AgentSwarmToolTest {
    @Test
    fun runsIndependentSubtasksInParallelWithinConfiguredLimit() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val tool = AgentSwarmTool { task, context ->
            assertEquals("parent context", context)
            val current = active.incrementAndGet()
            maxActive.updateAndGet { previous -> maxOf(previous, current) }
            delay(80)
            active.decrementAndGet()
            "Completed ${task.id}"
        }
        val tasks = JSONArray()
            .put(JSONObject().put("id", "research").put("specialty", "Research").put("task", "Research the topic"))
            .put(JSONObject().put("id", "review").put("specialty", "Review").put("task", "Review the design"))
            .put(JSONObject().put("id", "test").put("specialty", "Testing").put("task", "Propose test cases"))
        val result = tool.execute(
            ToolRequest(
                arguments = mapOf("tasks" to tasks.toString(), "max_parallel" to "2"),
                agentContext = "parent context"
            )
        )
        assertTrue(result.success)
        assertEquals(2, maxActive.get())
        assertEquals(3, JSONObject(result.output).optJSONArray("results")?.length())
    }

    @Test
    fun returnsPartialResultsWhenOneSubagentFails() = runBlocking {
        val tool = AgentSwarmTool { task, _ ->
            if (task.id == "broken") error("provider unavailable")
            "Useful finding"
        }
        val tasks = JSONArray()
            .put(JSONObject().put("id", "good").put("task", "Complete analysis A"))
            .put(JSONObject().put("id", "broken").put("task", "Complete analysis B"))
        val result = tool.execute(ToolRequest(arguments = mapOf("tasks" to tasks.toString())))
        assertTrue(result.success)
        val json = JSONObject(result.output)
        assertEquals("partial", json.optString("status"))
        assertEquals(1, json.optInt("completed"))
        assertEquals(1, json.optInt("failed"))
    }

    @Test
    fun rejectsInvalidSwarmSizesAndParallelism() = runBlocking {
        val tool = AgentSwarmTool { task, _ -> "Done: ${task.id}" }
        val single = JSONArray().put(JSONObject().put("task", "Only one"))
        val tooMany = JSONArray().apply {
            repeat(AgentSwarmTool.MAX_TASKS + 1) { index ->
                put(JSONObject().put("task", "Task " + (index + 1)))
            }
        }
        val tasks = JSONArray().put(JSONObject().put("task", "1")).put(JSONObject().put("task", "2"))
        assertFalse(tool.execute(ToolRequest(arguments = mapOf("tasks" to single.toString()))).success)
        assertFalse(tool.execute(ToolRequest(arguments = mapOf("tasks" to tooMany.toString()))).success)
        assertFalse(tool.execute(ToolRequest(arguments = mapOf("tasks" to tasks.toString(), "max_parallel" to "65"))).success)
    }


    @Test
    fun accepts64SubtasksAndUsesTheDefault64ParallelLimit() = runBlocking {
        val tasks = JSONArray().apply {
            repeat(AgentSwarmTool.MAX_TASKS) { index ->
                put(JSONObject().put("id", "task-" + (index + 1)).put("task", "Analyze independent area " + (index + 1)))
            }
        }
        val result = AgentSwarmTool { task, _ -> "Completed " + task.id }.execute(
            ToolRequest(arguments = mapOf("tasks" to tasks.toString()))
        )
        assertTrue(result.success)
        val json = JSONObject(result.output)
        assertEquals("completed", json.optString("status"))
        assertEquals(64, json.optInt("completed"))
        assertEquals(64, json.optInt("max_parallel"))
        assertEquals(64, json.optInt("configured_max_parallel"))
    }

    @Test
    fun modelCannotExceedTheSavedUserConcurrencyLimit() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val tasks = JSONArray().apply {
            repeat(6) { index ->
                put(JSONObject().put("id", "limited-" + (index + 1)).put("task", "Analyze area " + (index + 1)))
            }
        }
        val tool = AgentSwarmTool(configuredMaxParallelism = { 2 }) { task, _ ->
            val current = active.incrementAndGet()
            maxActive.updateAndGet { previous -> maxOf(previous, current) }
            delay(60)
            active.decrementAndGet()
            "Completed " + task.id
        }
        val result = tool.execute(
            ToolRequest(arguments = mapOf("tasks" to tasks.toString(), "max_parallel" to "64"))
        )
        assertTrue(result.success)
        val json = JSONObject(result.output)
        assertEquals(2, maxActive.get())
        assertEquals(2, json.optInt("max_parallel"))
        assertEquals(2, json.optInt("configured_max_parallel"))
    }

    @Test
    fun extractsOnlyTextFromBoundedRecentConversationContext() {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "Do not forward system prompts."))
            .put(JSONObject().put("role", "user").put("content", "Inspect the application architecture."))
            .put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "text").put("text", "The relevant UI is in Settings."))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/png;base64,secret")))))
        val context = AgentSwarmTool.extractConversationContext(messages)
        assertTrue(context.contains("Inspect the application architecture."))
        assertTrue(context.contains("The relevant UI is in Settings."))
        assertTrue(context.contains("Image omitted"))
        assertFalse(context.contains("data:image"))
        assertFalse(context.contains("Do not forward system prompts."))
    }
    @Test
    fun emitsLifecycleEventsOnlyWhenChildRequestsActuallyStartAndFinish() = runBlocking {
        val observed = Collections.synchronizedList(mutableListOf<com.cndrih.oreshnik.data.SwarmLifecycleEvent>())
        val tasks = JSONArray()
            .put(JSONObject().put("id", "r1").put("specialty", "Researcher").put("swarm", "Research").put("task", "Research area one"))
            .put(JSONObject().put("id", "a1").put("specialty", "Analyst").put("swarm", "Analysis").put("task", "Analyze area one"))
            .put(JSONObject().put("id", "c1").put("specialty", "Developer").put("swarm", "Coding").put("task", "Review a code sample"))
        val tool = AgentSwarmTool(configuredMaxParallelism = { 1 }) { task, _ ->
            delay(25)
            "Completed ${task.id}"
        }

        val result = tool.execute(
            ToolRequest(
                arguments = mapOf("tasks" to tasks.toString()),
                taskId = "run-actual",
                onSwarmEvent = { event -> observed.add(event) }
            )
        )

        assertTrue(result.success)
        val events = synchronized(observed) { observed.toList() }
        assertEquals(SwarmLifecycleEventType.INITIALIZING, events.first().type)
        assertEquals(1, events.count { it.type == SwarmLifecycleEventType.INITIALIZING })
        assertEquals(3, events.count { it.type == SwarmLifecycleEventType.AGENT_STARTED })
        assertEquals(3, events.count { it.type == SwarmLifecycleEventType.AGENT_COMPLETED })
        assertEquals(0, events.count { it.type == SwarmLifecycleEventType.AGENT_FAILED })
        assertEquals(1, events.count { it.type == SwarmLifecycleEventType.ORCHESTRATION_COMPLETED })
        assertTrue(events.filter { it.type == SwarmLifecycleEventType.AGENT_STARTED }
            .all { it.runId == "run-actual" && it.atEpochMillis > 0L })
        val initialization = events.first()
        assertEquals(setOf("Research", "Analysis", "Coding"), initialization.agents.map { it.swarmName }.toSet())
        assertTrue(events.indexOfFirst { it.type == SwarmLifecycleEventType.AGENT_STARTED } > 0)
    }

    @Test
    fun forwardsTheEnabledToolExecutorToEachRecruitedChild() = runBlocking {
        val definitions = JSONArray().put(
            JSONObject().put("type", "function").put("function",
                JSONObject().put("name", "workspace_command_run"))
        )
        val executions = AtomicInteger(0)
        val access = com.cndrih.oreshnik.tools.AgentSubagentToolAccess(
            definitions = definitions,
            execute = { subagentId, toolName, arguments ->
                assertEquals("workspace_command_run", toolName)
                assertTrue(subagentId.startsWith("worker-"))
                assertEquals("npm", arguments.optString("command"))
                executions.incrementAndGet()
                ToolResult(true, "BUILD SUCCESSFUL")
            }
        )
        val tasks = JSONArray()
            .put(JSONObject().put("id", "worker-1").put("specialty", "Build").put("task", "Run the project build"))
            .put(JSONObject().put("id", "worker-2").put("specialty", "Tests").put("task", "Run the test suite"))
        val tool = AgentSwarmTool { task, _, _ ->
            val childAccess = task.toolAccess ?: error("Child did not receive enabled tool access")
            assertEquals(1, childAccess.definitions.length())
            val result = childAccess.execute(
                task.id,
                "workspace_command_run",
                JSONObject().put("command", "npm").put("args", JSONArray().put("test"))
            )
            assertTrue(result.success)
            result.output
        }
        val result = tool.execute(
            ToolRequest(
                arguments = mapOf("tasks" to tasks.toString()),
                taskId = "tools-run",
                subagentToolAccess = access
            )
        )
        assertTrue(result.success)
        assertEquals(2, executions.get())
    }

}
