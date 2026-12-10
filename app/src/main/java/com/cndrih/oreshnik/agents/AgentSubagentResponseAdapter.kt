package com.cndrih.oreshnik.agents

import org.json.JSONObject

/**
 * Normalizes provider responses consumed by specialist agents.
 *
 * OpenAiCompatibleClient.streamWithTools() already returns the assistant message (role/content/
 * tool_calls), not the outer Chat Completions { choices: [...] } response envelope. The envelope
 * branch is retained for compatibility with adapters that do return the raw response body.
 */
internal object AgentSubagentResponseAdapter {
    fun assistantMessage(response: JSONObject): JSONObject? {
        val wrapped = response.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
        if (wrapped != null) return wrapped

        val role = response.optString("role").trim()
        return response.takeIf {
            role.equals("assistant", ignoreCase = true) ||
                it.has("tool_calls") ||
                it.has("content")
        }
    }
}
