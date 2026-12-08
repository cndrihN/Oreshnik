package com.cndrih.oreshnik.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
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
import com.cndrih.oreshnik.AppFileLogger
import org.junit.Assert.fail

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
    fun returnsPartialResultsAndReportsAccurateCompletionDetail() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<com.cndrih.oreshnik.data.SwarmLifecycleEvent>())
        val tool = AgentSwarmTool { task, _ ->
            if (task.id == "broken") error("provider unavailable")
            "Useful finding"
        }
        val tasks = JSONArray()
            .put(JSONObject().put("id", "good").put("task", "Complete analysis A"))
            .put(JSONObject().put("id", "broken").put("task", "Complete analysis B"))
        val result = tool.execute(ToolRequest(
            arguments = mapOf("tasks" to tasks.toString()),
            onSwarmEvent = { events.add(it) }
        ))
        assertTrue(result.success)
        val json = JSONObject(result.output)
        assertEquals("partial", json.optString("status"))
        assertEquals(1, json.optInt("completed"))
        assertEquals(1, json.optInt("failed"))
        assertTrue(events.any {
            it.type == SwarmLifecycleEventType.ORCHESTRATION_COMPLETED &&
                it.detail.contains("Completed 1 of 2") && it.detail.contains("1 failed")
        })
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
    fun accepts64SubtasksButUsesPhoneSafeDefaultParallelism() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val tasks = JSONArray().apply {
            repeat(AgentSwarmTool.MAX_TASKS) { index ->
                put(JSONObject().put("id", "task-" + (index + 1)).put("task", "Analyze independent area " + (index + 1)))
            }
        }
        val result = AgentSwarmTool { task, _ ->
            val current = active.incrementAndGet()
            maxActive.updateAndGet { previous -> maxOf(previous, current) }
            delay(10)
            active.decrementAndGet()
            "Completed " + task.id
        }.execute(ToolRequest(arguments = mapOf("tasks" to tasks.toString())))
        assertTrue(result.success)
        val json = JSONObject(result.output)
        assertEquals("completed", json.optString("status"))
        assertEquals(64, json.optInt("completed"))
        assertEquals(AgentSwarmTool.DEFAULT_PARALLELISM, maxActive.get())
        assertEquals(AgentSwarmTool.DEFAULT_PARALLELISM, json.optInt("max_parallel"))
        assertEquals(AgentSwarmTool.DEFAULT_PARALLELISM, json.optInt("configured_max_parallel"))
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
            .all { it.runId != "run-actual" && it.taskRunId == "run-actual" && it.atEpochMillis > 0L })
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
            execute = { swarmRunId, subagentId, toolName, arguments ->
                assertTrue(swarmRunId.isNotBlank())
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
        val tool = AgentSwarmTool { task, _ ->
            val childAccess = task.toolAccess ?: error("Child did not receive enabled tool access")
            assertEquals(1, childAccess.definitions.length())
            assertFalse(task.swarmRunId.isBlank())
            val result = childAccess.execute(
                task.swarmRunId,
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

    @Test
    fun latestUserRequestSurvivesLargeOlderToolOutputs() {
        val messages = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "Older request"))
            .put(JSONObject().put("role", "tool").put("content", "OLD_TOOL_OUTPUT_" + "x".repeat(25_000)))
            .put(JSONObject().put("role", "user").put("content", "LATEST USER REQUEST: implement the approval-safe swarm fix"))
        repeat(20) { index ->
            messages.put(JSONObject().put("role", "tool").put("content", "RECENT_TOOL_OUTPUT_$index " + "x".repeat(2_000)))
        }
        val context = AgentSwarmTool.extractConversationContext(messages)
        assertTrue(context.contains("LATEST USER REQUEST: implement the approval-safe swarm fix"))
        assertFalse(context.contains("OLD_TOOL_OUTPUT_" + "x".repeat(2_000)))
    }

    @Test
    fun sharedRedactorCoversJsonBearerAndProviderKeyFormats() {
        val input = """{"api_key":"json-secret-123","Authorization":"Bearer abc.def.ghi","other":"AIza123456789012345678901234567890123456","nv":"nvapi-12345678901234567890","openai":"sk-proj-12345678901234567890"}"""
        val safe = AppFileLogger.redactForDiagnostics(input, 2_000)
        assertFalse(safe.contains("json-secret-123"))
        assertFalse(safe.contains("abc.def.ghi"))
        assertFalse(safe.contains("AIza123456789012345678901234567890123456"))
        assertFalse(safe.contains("nvapi-12345678901234567890"))
        assertFalse(safe.contains("sk-proj-12345678901234567890"))
    }

    @Test
    fun rejectsSubagentIdsLongerThanTheLifecycleStorageLimit() = runBlocking {
        val tasks = JSONArray()
            .put(JSONObject().put("id", "x".repeat(65)).put("task", "Long id"))
            .put(JSONObject().put("id", "second").put("task", "Second task"))
        val result = AgentSwarmTool { _, _ -> "Done" }.execute(
            ToolRequest(arguments = mapOf("tasks" to tasks.toString()))
        )
        assertFalse(result.success)
        assertEquals("invalid_arguments", result.errorCode)
    }

    @Test
    fun fatalChildErrorEmitsOrchestrationFailedBeforeRethrowing() = runBlocking {
        val observed = Collections.synchronizedList(mutableListOf<com.cndrih.oreshnik.data.SwarmLifecycleEvent>())
        val tasks = JSONArray()
            .put(JSONObject().put("id", "fatal").put("task", "Trigger fatal failure"))
            .put(JSONObject().put("id", "other").put("task", "Other work"))
        val tool = AgentSwarmTool(configuredMaxParallelism = { 1 }) { task, _ ->
            if (task.id == "fatal") throw AssertionError("fatal test")
            "Done"
        }
        try {
            tool.execute(ToolRequest(
                arguments = mapOf("tasks" to tasks.toString()),
                taskId = "parent-task",
                onSwarmEvent = { observed.add(it) }
            ))
            fail("Fatal child error should be rethrown")
        } catch (expected: AssertionError) {
            assertEquals("fatal test", expected.message)
        }
        assertTrue(observed.any { it.type == SwarmLifecycleEventType.ORCHESTRATION_FAILED })
        assertTrue(observed.filter { it.type == SwarmLifecycleEventType.INITIALIZING }
            .all { it.runId != "parent-task" && it.taskRunId == "parent-task" })
    }

    @Test
    fun aggregateFindingsAreBoundedAndKeepEachChildConclusion() = runBlocking {
        val tasks = JSONArray().apply {
            repeat(AgentSwarmTool.MAX_TASKS) { index ->
                put(JSONObject().put("id", "bounded-$index").put("task", "Inspect bounded output area $index"))
            }
        }
        val result = AgentSwarmTool { task, _ ->
            "START-${task.id}-" + "x".repeat(30_000) + "-FINAL-${task.id}"
        }.execute(ToolRequest(arguments = mapOf("tasks" to tasks.toString())))
        assertTrue(result.success)
        val findings = JSONObject(result.output).getJSONArray("results")
        assertEquals(AgentSwarmTool.MAX_TASKS, findings.length())
        var aggregateChars = 0
        for (index in 0 until findings.length()) {
            val item = findings.getJSONObject(index)
            val text = item.getString("findings")
            aggregateChars += text.length
            assertTrue(text.contains("[truncated; latest output preserved]"))
            assertTrue(text.endsWith("-FINAL-${item.getString("id")}"))
        }
        assertTrue("Aggregate child findings should stay bounded", aggregateChars <= 16_000)
    }

    @Test
    fun parentCancellationCancelsChildAndPersistsTerminalLifecycleState() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val events = Collections.synchronizedList(mutableListOf<com.cndrih.oreshnik.data.SwarmLifecycleEvent>())
        val tasks = JSONArray()
            .put(JSONObject().put("id", "waiting-a").put("task", "Wait until cancelled A"))
            .put(JSONObject().put("id", "waiting-b").put("task", "Wait until cancelled B"))
        val tool = AgentSwarmTool(configuredMaxParallelism = { 1 }) { _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val job = launch {
            tool.execute(ToolRequest(
                arguments = mapOf("tasks" to tasks.toString()),
                taskId = "parent-run",
                onSwarmEvent = { events.add(it) }
            ))
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(events.any {
            it.type == SwarmLifecycleEventType.ORCHESTRATION_FAILED &&
                it.detail.contains("cancelled", ignoreCase = true)
        })
    }

}
