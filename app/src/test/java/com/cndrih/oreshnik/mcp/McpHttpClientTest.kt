package com.cndrih.oreshnik.mcp

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class McpHttpClientTest {
    private val client = McpHttpClient()

    @Test
    fun parsesPlainJsonRpcResponse() {
        val parsed = client.parseRpcResponse("""{"jsonrpc":"2.0","id":1,"result":{"value":7}}""")
        assertEquals(7, parsed.getJSONObject("result").getInt("value"))
    }

    @Test
    fun parsesServerSentEventJsonRpcResponse() {
        val parsed = client.parseRpcResponse(
            "event: message\n: heartbeat\ndata: {\"jsonrpc\":\"2.0\",\n" +
                "data: \"id\":2,\"result\":{\"ok\":true}}\n\n"
        )
        assertEquals(true, parsed.getJSONObject("result").getBoolean("ok"))
    }

    @Test
    fun rejectsJsonRpcPayloadLargerThanResponseBudget() {
        val huge = "{\"result\":\"" + "x".repeat(512 * 1024) + "\"}"
        assertThrows(IllegalArgumentException::class.java) { client.parseRpcResponse(huge) }
    }

    @Test
    fun rejectsKnownOversizedHttpBodyBeforeReading() {
        val body = "x".repeat(512 * 1024 + 1).toResponseBodyForTest()
        assertThrows(IllegalStateException::class.java) { client.readBoundedBody(response(body)) }
    }

    @Test
    fun rejectsUnknownLengthBodyWhenStreamExceedsBudget() {
        val source: BufferedSource = Buffer().writeUtf8("x".repeat(512 * 1024 + 1))
        val body = object : ResponseBody() {
            override fun contentType() = null
            override fun contentLength() = -1L
            override fun source(): BufferedSource = source
        }
        assertThrows(IllegalStateException::class.java) { client.readBoundedBody(response(body)) }
    }

    @Test
    fun retriesOnlyExplicitExpiredSessions() {
        assertEquals(true, client.shouldRenewExpiredSession("session-1", "MCP session expired"))
        assertEquals(true, client.shouldRenewExpiredSession("session-1", "session not found"))
        assertEquals(false, client.shouldRenewExpiredSession("session-1", "MCP HTTP 404: Not Found"))
        assertEquals(false, client.shouldRenewExpiredSession(null, "session expired"))
    }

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
        assertThrows(IllegalArgumentException::class.java) { client.validateArguments(JSONObject(), schema) }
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

    @Test
    fun acceptsLargeButBoundedStringArguments() {
        val schema = JSONObject().put("type", "object")
            .put("properties", JSONObject().put("value",
                JSONObject().put("type", "string").put("maxLength", 10_000)))
        client.validateArguments(JSONObject().put("value", "x".repeat(8_000)), schema)
    }

    @Test
    fun rejectsUnsafeRegexPatterns() {
        val schema = JSONObject().put("type", "object")
            .put("properties", JSONObject().put("value", JSONObject().put("type", "string").put("pattern", "^(a+)+$")))
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(JSONObject().put("value", "aaaaaaaa"), schema)
        }
    }

    @Test
    fun rejectsExcessivelyDeepArguments() {
        var schema = JSONObject().put("type", "string")
        var value: Any = "leaf"
        repeat(18) {
            schema = JSONObject().put("type", "object")
                .put("properties", JSONObject().put("child", schema))
            value = JSONObject().put("child", value)
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(value as JSONObject, schema)
        }
    }

    @Test
    fun rejectsArgumentsExceedingByteBudget() {
        val hugeKey = "k".repeat(64 * 1024)
        assertThrows(IllegalArgumentException::class.java) {
            client.validateArguments(JSONObject().put(hugeKey, 1), JSONObject().put("type", "object"))
        }
    }

    private fun response(body: ResponseBody): Response =
        Response.Builder()
            .request(Request.Builder().url("https://example.invalid/mcp").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()

    private fun String.toResponseBodyForTest(): ResponseBody = object : ResponseBody() {
        private val buffer = Buffer().writeUtf8(this@toResponseBodyForTest)
        override fun contentType() = null
        override fun contentLength() = buffer.size
        override fun source(): BufferedSource = buffer
    }
}
