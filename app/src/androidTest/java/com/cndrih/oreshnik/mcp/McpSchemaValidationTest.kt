package com.cndrih.oreshnik.mcp

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class McpSchemaValidationTest {
    private val client = McpHttpClient()

    @Test
    fun acceptsValidNestedArguments() {
        val schema = JSONObject()
            .put("type", "object")
            .put("required", JSONArray().put("query").put("limit"))
            .put("additionalProperties", false)
            .put("properties", JSONObject()
                .put("query", JSONObject().put("type", "string").put("minLength", 2).put("maxLength", 80))
                .put("limit", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 20))
                .put("filters", JSONObject().put("type", "array")
                    .put("items", JSONObject().put("type", "string").put("enum", JSONArray().put("open").put("closed")))))
        val args = JSONObject().put("query", "status").put("limit", 10)
            .put("filters", JSONArray().put("open").put("closed"))
        client.validateArguments(args, schema)
    }

    @Test
    fun rejectsMissingRequiredAndUnexpectedProperties() {
        val schema = JSONObject().put("type", "object")
            .put("required", JSONArray().put("path"))
            .put("additionalProperties", false)
            .put("properties", JSONObject().put("path", JSONObject().put("type", "string")))
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(JSONObject(), schema)
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(JSONObject().put("path", "src").put("admin", true), schema)
        }
    }

    @Test
    fun rejectsOutOfRangeAndInvalidEnumValues() {
        val schema = JSONObject().put("type", "object")
            .put("properties", JSONObject()
                .put("count", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 5))
                .put("mode", JSONObject().put("type", "string").put("enum", JSONArray().put("read").put("write"))))
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(JSONObject().put("count", 9).put("mode", "read"), schema)
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(JSONObject().put("count", 3).put("mode", "root"), schema)
        }
    }

    @Test
    fun complexRemoteRegexPatternsDoNotBlockToolCalls() {
        val schema = JSONObject().put("type", "object")
            .put("properties", JSONObject()
                .put("code", JSONObject().put("type", "string").put("pattern", "^([a-z]+|[0-9]+)$")))
        // Complex patterns are left to the remote MCP server's JSON Schema validator.
        client.validateArguments(JSONObject().put("code", "not-matched-locally"), schema)
    }

    @Test
    fun rejectsWrongTypesAndPatternMismatch() {
        val schema = JSONObject().put("type", "object")
            .put("properties", JSONObject().put("id", JSONObject().put("type", "string").put("pattern", "^[a-z]{3,8}$")))
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(JSONObject().put("id", "INVALID-123"), schema)
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(JSONObject().put("id", 42), schema)
        }
    }
}
