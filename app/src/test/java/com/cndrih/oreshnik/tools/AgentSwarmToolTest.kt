package com.cndrih.oreshnik.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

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
        assertTrue(maxActive.get() in 2..2)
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
        val tooMany = JSONArray().put(JSONObject().put("task", "1"))
            .put(JSONObject().put("task", "2"))
            .put(JSONObject().put("task", "3"))
            .put(JSONObject().put("task", "4"))
            .put(JSONObject().put("task", "5"))
        val tasks = JSONArray().put(JSONObject().put("task", "1")).put(JSONObject().put("task", "2"))
        assertFalse(tool.execute(ToolRequest(arguments = mapOf("tasks" to single.toString()))).success)
        assertFalse(tool.execute(ToolRequest(arguments = mapOf("tasks" to tooMany.toString()))).success)
        assertFalse(tool.execute(ToolRequest(arguments = mapOf("tasks" to tasks.toString(), "max_parallel" to "8"))).success)
    }

    @Test
    fun extractsOnlyTextFromBoundedRecentConversationContext() {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "Do not forward system prompts."))
            .put(JSONObject().put("role", "user").put("content", "Inspect the application architecture."))
            .put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "text").put("text", "The relevant UI is in Settings."))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/png;base64,secret"))))
        val context = AgentSwarmTool.extractConversationContext(messages)
        assertTrue(context.contains("Inspect the application architecture."))
        assertTrue(context.contains("The relevant UI is in Settings."))
        assertTrue(context.contains("Image omitted"))
        assertFalse(context.contains("data:image"))
        assertFalse(context.contains("Do not forward system prompts."))
    }
}
