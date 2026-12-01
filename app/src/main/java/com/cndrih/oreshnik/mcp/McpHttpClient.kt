package com.cndrih.oreshnik.mcp

import com.cndrih.oreshnik.AppFileLogger

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

data class McpRemoteTool(
    val name: String,
    val description: String,
    val inputSchema: JSONObject
)

data class McpConnectionResult(
    val serverName: String,
    val protocolVersion: String,
    val tools: List<McpRemoteTool>,
    val sessionId: String?
)

data class McpToolCallOutcome(
    val result: JSONObject,
    val sessionId: String?,
    val refreshedTools: List<McpRemoteTool>? = null,
    val protocolVersion: String = "2025-03-26"
)

/**
 * Minimal MCP Streamable HTTP discovery client.
 * It performs initialize + notifications/initialized + tools/list only.
 * Remote calls are exposed as a separate method so the UI can require
 * explicit per-call approval before invoking a discovered tool.
 */
class McpHttpClient(
    private val bearerToken: String = "",
    private val customHeaders: Map<String, String> = emptyMap(),
    private val http: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
) {
    init {
        val reserved = setOf("authorization", "host", "content-length", "connection",
            "accept", "content-type", "mcp-protocol-version", "mcp-session-id")
        customHeaders.forEach { (name, value) ->
            require(name.isNotBlank() && name.none { it <= ' ' || it == ':' }) { "Invalid custom HTTP header name." }
            require(name.lowercase() !in reserved) { "This HTTP header is reserved and cannot be overridden." }
            require(value.none { it == '\r' || it == '\n' }) { "HTTP header values cannot contain new lines." }
        }
    }

    suspend fun callTool(
        profile: McpServerProfile,
        sessionId: String?,
        toolName: String,
        arguments: JSONObject,
        inputSchema: JSONObject = JSONObject()
    ): JSONObject {
        require(profile.enabled) { "Enable this server profile before calling tools." }
        // The caller must obtain explicit user approval immediately before invoking this method.
        require(profile.transport == "streamable_http") { "Only Streamable HTTP is supported." }
        require(profile.endpoint.startsWith("https://")) { "MCP endpoints must use HTTPS." }
        require(toolName.isNotBlank()) { "Tool name cannot be blank." }
        validateArguments(arguments, inputSchema)

        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", System.currentTimeMillis())
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", toolName).put("arguments", arguments))
        val request = Request.Builder()
            .url(profile.endpoint)
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", profile.protocolVersion)
            .apply { if (bearerToken.isNotBlank()) header("Authorization", "Bearer $bearerToken") }
            .apply { customHeaders.forEach { (name, value) -> header(name, value) } }
            .apply { sessionId?.let { header("Mcp-Session-Id", it) } }
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(request).awaitResponse().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("MCP HTTP ${response.code}: ${response.message}")
            val raw = response.body?.string().orEmpty()
            require(raw.isNotBlank()) { "MCP server returned an empty tool result." }
            val result = parseRpcResponse(raw)
            result.optJSONObject("error")?.let {
                throw IllegalStateException("MCP tool call failed: ${it.optString("message", "Unknown error")}")
            }
            return result.optJSONObject("result") ?: result
        }
    }

    /**
     * Retry once after a server reports that a previously negotiated session has expired.
     * Only HTTP 404/410 session failures are retried; validation, authorization and tool
     * execution errors are surfaced without replaying a potentially side-effecting call.
     */
    suspend fun callToolWithRecovery(
        profile: McpServerProfile,
        sessionId: String?,
        toolName: String,
        arguments: JSONObject,
        inputSchema: JSONObject = JSONObject()
    ): McpToolCallOutcome {
        try {
            return McpToolCallOutcome(
                result = callTool(profile, sessionId, toolName, arguments, inputSchema),
                sessionId = sessionId,
                protocolVersion = profile.protocolVersion
            )
        } catch (error: IllegalStateException) {
            val message = error.message.orEmpty()
            val expiredSession = sessionId != null &&
                (message.contains("MCP HTTP 404") || message.contains("MCP HTTP 410") ||
                 message.contains("session not found", ignoreCase = true) ||
                 message.contains("session expired", ignoreCase = true))
            if (!expiredSession) {
                AppFileLogger.error("MCP", "Remote tool call failed for ${profile.name}/$toolName", error)
                throw error
            }
        }

        val refreshed = discover(profile)
        val refreshedTool = refreshed.tools.firstOrNull { it.name == toolName }
            ?: throw IllegalStateException("MCP session was renewed, but the server no longer advertises '$toolName'.")
        // Validate and execute against the latest schema after reconnect; a server may
        // have changed its tool contract while the old session was expired.
        val refreshedProfile = profile.copy(protocolVersion = refreshed.protocolVersion)
        val result = callTool(refreshedProfile, refreshed.sessionId, toolName, arguments, refreshedTool.inputSchema)
        return McpToolCallOutcome(result, refreshed.sessionId, refreshed.tools, refreshed.protocolVersion)
    }

    internal fun validateArguments(arguments: JSONObject, schema: JSONObject) {
        validateValue(arguments, schema, "$")
    }

    /** Validate the JSON Schema subset commonly emitted by MCP tool definitions. */
    private fun validateValue(value: Any?, schema: JSONObject, path: String) {
        val declaredType = schema.opt("type")
        val types = when (declaredType) {
            is String -> listOf(declaredType)
            is JSONArray -> (0 until declaredType.length()).map { declaredType.optString(it) }
            else -> emptyList()
        }
        if (types.isNotEmpty()) {
            require(types.any { matchesType(value, it) }) {
                "${path} must be ${types.joinToString(" or ")}"
            }
        }

        if (schema.has("enum")) {
            val allowed = schema.optJSONArray("enum") ?: error("Invalid enum schema at $path")
            require((0 until allowed.length()).any { jsonValuesEqual(value, allowed.opt(it)) }) {
                "$path must match one of the allowed values"
            }
        }
        if (schema.has("const")) {
            require(jsonValuesEqual(value, schema.opt("const"))) { "$path must equal the declared constant" }
        }

        when (value) {
            is JSONObject -> {
                val required = schema.optJSONArray("required") ?: JSONArray()
                for (i in 0 until required.length()) {
                    val key = required.optString(i)
                    require(value.has(key) && !value.isNull(key)) { "Missing required argument: ${childPath(path, key)}" }
                }
                val properties = schema.optJSONObject("properties") ?: JSONObject()
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val childSchema = properties.optJSONObject(key)
                    if (childSchema != null) {
                        validateValue(value.opt(key), childSchema, childPath(path, key))
                    } else if (schema.opt("additionalProperties") == false) {
                        throw IllegalArgumentException("Unexpected argument: ${childPath(path, key)}")
                    } else {
                        val additionalSchema = schema.optJSONObject("additionalProperties")
                        if (additionalSchema != null) validateValue(value.opt(key), additionalSchema, childPath(path, key))
                    }
                }
            }
            is JSONArray -> {
                val min = schema.optInt("minItems", -1)
                val max = schema.optInt("maxItems", -1)
                if (min >= 0) require(value.length() >= min) { "$path must contain at least $min items" }
                if (max >= 0) require(value.length() <= max) { "$path must contain at most $max items" }
                schema.optJSONObject("items")?.let { itemSchema ->
                    for (i in 0 until value.length()) validateValue(value.opt(i), itemSchema, "$path[$i]")
                }
            }
            is String -> {
                val min = schema.optInt("minLength", -1)
                val max = schema.optInt("maxLength", -1)
                if (min >= 0) require(value.length >= min) { "$path is shorter than $min characters" }
                if (max >= 0) require(value.length <= max) { "$path is longer than $max characters" }
                schema.optString("pattern").takeIf { it.isNotBlank() }?.let { pattern ->
                    val matches = runCatching { Regex(pattern).containsMatchIn(value) }.getOrElse {
                        throw IllegalArgumentException("The server supplied an invalid pattern for $path")
                    }
                    require(matches) { "$path does not match the required format" }
                }
            }
            is Number -> {
                val number = value.toDouble()
                if (schema.has("minimum")) require(number >= schema.optDouble("minimum")) { "$path is below its minimum" }
                if (schema.has("maximum")) require(number <= schema.optDouble("maximum")) { "$path exceeds its maximum" }
                if (schema.has("exclusiveMinimum")) require(number > schema.optDouble("exclusiveMinimum")) { "$path must be greater than its exclusive minimum" }
                if (schema.has("exclusiveMaximum")) require(number < schema.optDouble("exclusiveMaximum")) { "$path must be less than its exclusive maximum" }
            }
        }
    }

    private fun matchesType(value: Any?, type: String): Boolean = when (type) {
        "object" -> value is JSONObject
        "array" -> value is JSONArray
        "string" -> value is String
        "boolean" -> value is Boolean
        "integer" -> value is Number && value.toDouble().isFinite() && value.toDouble() % 1.0 == 0.0
        "number" -> value is Number && value.toDouble().isFinite()
        "null" -> value == null || value === JSONObject.NULL
        else -> false
    }

    private fun childPath(parent: String, child: String): String =
        if (parent == "$") "$.$child" else "$parent.$child"

    private fun jsonValuesEqual(left: Any?, right: Any?): Boolean {
        if (left is Number && right is Number) return left.toDouble() == right.toDouble()
        return left == right || (left === JSONObject.NULL && right == null) || (right === JSONObject.NULL && left == null)
    }

    /**
     * Parse either a plain JSON-RPC response or an SSE response. SSE events can
     * contain multiple data lines; ignore comments/heartbeats and choose the last
     * complete JSON-RPC message in the response body.
     */
    private fun parseRpcResponse(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) return JSONObject(trimmed)
        val candidates = mutableListOf<String>()
        val eventData = mutableListOf<String>()
        for (line in raw.lineSequence()) {
            when {
                line.isBlank() -> {
                    if (eventData.isNotEmpty()) {
                        candidates += eventData.joinToString("\n")
                        eventData.clear()
                    }
                }
                line.startsWith(":") -> Unit
                line.startsWith("data:") -> eventData += line.removePrefix("data:").removePrefix(" ")
            }
        }
        if (eventData.isNotEmpty()) candidates += eventData.joinToString("\n")
        return candidates.asReversed().firstNotNullOfOrNull { candidate ->
            runCatching { JSONObject(candidate) }.getOrNull()
        } ?: throw IllegalStateException("MCP server returned no valid JSON-RPC response.")
    }

    /**
     * OkHttp callback bridge: cancelling the calling coroutine cancels the socket call,
     * so Stop in the agent UI does not leave an MCP request running in the background.
     */
    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
    }

    suspend fun discover(profile: McpServerProfile): McpConnectionResult {
        require(profile.enabled) { "Enable this server profile before connecting." }
        require(profile.transport == "streamable_http") {
            "This build currently supports Streamable HTTP. SSE transport is not implemented yet."
        }
        require(profile.endpoint.startsWith("https://")) {
            "MCP endpoints must use HTTPS."
        }

        var sessionId: String? = null
        var negotiatedProtocolVersion = profile.protocolVersion
        var requestId = 1

        suspend fun post(payload: JSONObject, expectJson: Boolean = true): JSONObject? {
            val request = Request.Builder()
                .url(profile.endpoint)
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", negotiatedProtocolVersion)
                .apply { if (bearerToken.isNotBlank()) header("Authorization", "Bearer $bearerToken") }
                .apply { customHeaders.forEach { (name, value) -> header(name, value) } }
                .apply { sessionId?.let { header("Mcp-Session-Id", it) } }
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            http.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("MCP HTTP ${response.code}: ${response.message}")
                }
                response.header("Mcp-Session-Id")?.let { sessionId = it }
                if (!expectJson || response.code == 202) return null
                val raw = response.body?.string().orEmpty()
                if (raw.isBlank()) return null
                return parseRpcResponse(raw)
            }
        }

        val initialize = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", requestId++)
            .put("method", "initialize")
            .put("params", JSONObject()
                .put("protocolVersion", "2025-03-26")
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "AI-CN Android").put("version", "0.1.0")))
        val initResponse = post(initialize) ?: error("MCP server returned no initialize response")
        initResponse.optJSONObject("error")?.let {
            error("MCP initialize failed: ${it.optString("message", "Unknown error")}")
        }
        val initResult = initResponse.optJSONObject("result") ?: error("Invalid MCP initialize response")
        negotiatedProtocolVersion = initResult.optString("protocolVersion")
            .takeIf { it.isNotBlank() }
            ?: error("MCP server did not negotiate a protocol version")
        post(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), false)

        // MCP tools/list is cursor-paginated. Fetch every page with a hard safety
        // limit so large servers are fully represented without an infinite loop.
        val discovered = linkedMapOf<String, McpRemoteTool>()
        var cursor: String? = null
        var pageCount = 0
        do {
            check(++pageCount <= 100) { "MCP server exceeded the 100-page tools/list safety limit." }
            val params = JSONObject()
            cursor?.let { params.put("cursor", it) }
            val listResponse = post(JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", requestId++)
                .put("method", "tools/list")
                .put("params", params)) ?: error("MCP server returned no tools/list response")
            listResponse.optJSONObject("error")?.let {
                error("MCP tools/list failed: ${it.optString("message", "Unknown error")}")
            }
            val listResult = listResponse.optJSONObject("result")
                ?: error("Invalid MCP tools/list response: missing result")
            val toolArray = listResult.optJSONArray("tools")
                ?: error("Invalid MCP tools/list response: missing tools array")
            for (index in 0 until toolArray.length()) {
                val item = toolArray.getJSONObject(index)
                val name = item.optString("name").trim()
                require(name.isNotEmpty() && name.length <= 128) { "MCP server advertised a tool name outside the 1-128 character limit." }
                require(!discovered.containsKey(name)) { "MCP server advertised duplicate tool name '$name'." }
                check(discovered.size < 1_000) { "MCP server exceeded the 1,000-tool discovery safety limit." }
                val schema = item.optJSONObject("inputSchema") ?: JSONObject()
                require(schema.toString().length <= 32_768) { "MCP tool '$name' has a schema larger than 32 KB." }
                discovered[name] = McpRemoteTool(
                    name = name,
                    description = item.optString("description").take(2_000),
                    inputSchema = schema
                )
            }
            cursor = listResult.optString("nextCursor").takeIf { it.isNotBlank() && it != "null" }
        } while (cursor != null)
        val tools = discovered.values.toList()
        return McpConnectionResult(
            serverName = initResult.optJSONObject("serverInfo")?.optString("name").orEmpty(),
            protocolVersion = negotiatedProtocolVersion,
            tools = tools,
            sessionId = sessionId
        )
    }
}
