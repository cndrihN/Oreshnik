package com.cndrih.oreshnik.agents

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AgentSubagentResponseAdapterTest {
    @Test
    fun acceptsTheAssistantMessageReturnedByStreamWithTools() {
        val toolCall = JSONObject()
            .put("id", "call-1")
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "workspace_files")
                .put("arguments", """{"action":"list","path":"."}"""))
        val response = JSONObject()
            .put("role", "assistant")
            .put("content", JSONObject.NULL)
            .put("tool_calls", JSONArray().put(toolCall))

        val message = AgentSubagentResponseAdapter.assistantMessage(response)

        assertNotNull(message)
        assertEquals("assistant", message?.optString("role"))
        assertEquals("workspace_files",
            message?.optJSONArray("tool_calls")?.optJSONObject(0)
                ?.optJSONObject("function")?.optString("name"))
    }

    @Test
    fun acceptsDirectTextOnlyAssistantMessages() {
        val response = JSONObject()
            .put("role", "assistant")
            .put("content", "Completed the assigned analysis.")

        val message = AgentSubagentResponseAdapter.assistantMessage(response)

        assertNotNull(message)
        assertEquals("Completed the assigned analysis.", message?.optString("content"))
    }

    @Test
    fun acceptsLegacyRawChatCompletionEnvelopes() {
        val inner = JSONObject().put("role", "assistant").put("content", "Legacy response")
        val response = JSONObject().put("choices", JSONArray().put(
            JSONObject().put("message", inner)
        ))

        val message = AgentSubagentResponseAdapter.assistantMessage(response)

        assertNotNull(message)
        assertEquals("Legacy response", message?.optString("content"))
    }

    @Test
    fun rejectsObjectsThatAreNotAssistantResponses() {
        assertNull(AgentSubagentResponseAdapter.assistantMessage(
            JSONObject().put("error", JSONObject().put("message", "provider failure"))
        ))
    }
}
