package com.cndrih.oreshnik.mcp

import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

data class McpRemoteTool(
    val name: String,
    val description: String,
    val inputSchema: JSONObject,
    val annotations: JSONObject = JSONObject()
)

data class McpConnectionResult(
    val serverName: String,
    val protocolVersion: String,
    val tools: List<McpRemoteTool>,
    val sessionId: String?
)

/**
 * Retained name for source compatibility with the existing MCP validation tests.
 * Network protocol, session handling, tool discovery and calls are implemented by
 * [McpSdkConnectionManager] using the official Model Context Protocol Kotlin SDK.
 */
class McpHttpClient {
    internal fun validateArguments(arguments: JSONObject, schema: JSONObject) =
        McpToolArgumentValidator.validateArguments(arguments, schema)

    internal fun shouldRenewExpiredSession(sessionId: String?, message: String): Boolean {
        if (sessionId.isNullOrBlank()) return false
        return message.contains("session not found", ignoreCase = true) ||
            message.contains("session expired", ignoreCase = true) ||
            message.contains("invalid session", ignoreCase = true)
    }

    internal fun readBoundedBody(response: Response): String =
        McpHttpResponseReader.read(response, MAX_RESPONSE_BYTES, "MCP response")

    internal fun parseRpcResponse(raw: String): JSONObject {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_RESPONSE_BYTES) {
            "MCP response exceeds the 512 KB safety limit."
        }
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

    private companion object {
        const val MAX_RESPONSE_BYTES = 512 * 1024
    }
}

/** Defensive JSON-schema subset validation retained at the app boundary before SDK tool calls. */
internal object McpToolArgumentValidator {
    fun validateArguments(arguments: JSONObject, schema: JSONObject) {
        require(arguments.toString().toByteArray(Charsets.UTF_8).size <= MAX_ARGUMENT_BYTES) {
            "MCP tool arguments exceed the 64 KB safety limit."
        }
        validateValue(arguments, schema, "$", 0)
    }

    private fun validateValue(value: Any?, schema: JSONObject, path: String, depth: Int) {
        require(depth <= MAX_SCHEMA_DEPTH) { "MCP tool schema nesting exceeds the safety limit at $path." }
        val declaredType = schema.opt("type")
        val types = when (declaredType) {
            is String -> listOf(declaredType)
            is JSONArray -> (0 until declaredType.length()).map { declaredType.optString(it) }
            else -> emptyList()
        }
        if (types.isNotEmpty()) {
            require(types.any { matchesType(value, it) }) {
                "$path must be ${types.joinToString(" or ")}"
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
                require(value.length() <= MAX_OBJECT_PROPERTIES) { "$path contains too many properties." }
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
                        validateValue(value.opt(key), childSchema, childPath(path, key), depth + 1)
                    } else if (schema.opt("additionalProperties") == false) {
                        throw IllegalArgumentException("Unexpected argument: ${childPath(path, key)}")
                    } else {
                        schema.optJSONObject("additionalProperties")?.let {
                            validateValue(value.opt(key), it, childPath(path, key), depth + 1)
                        }
                    }
                }
            }
            is JSONArray -> {
                val min = schema.optInt("minItems", -1)
                val max = schema.optInt("maxItems", -1)
                if (min >= 0) require(value.length() >= min) { "$path must contain at least $min items" }
                require(value.length() <= MAX_ARRAY_ITEMS) { "$path contains too many items." }
                if (max >= 0) require(value.length() <= max) { "$path must contain at most $max items" }
                schema.optJSONObject("items")?.let { itemSchema ->
                    for (index in 0 until value.length()) {
                        validateValue(value.opt(index), itemSchema, "$path[$index]", depth + 1)
                    }
                }
            }
            is String -> {
                require(value.length <= MAX_STRING_LENGTH) { "$path is longer than the 32768 character safety limit." }
                val min = schema.optInt("minLength", -1)
                val max = schema.optInt("maxLength", -1)
                if (min >= 0) require(value.length >= min) { "$path is shorter than $min characters" }
                if (max >= 0) require(value.length <= max) { "$path is longer than $max characters" }
                schema.optString("pattern").takeIf { it.isNotBlank() }?.let { pattern ->
                    // Never execute a pattern with known catastrophic-backtracking features.
                    // Unsupported constructs remain the remote server's responsibility, but a
                    // detected nested quantifier/back-reference is rejected rather than skipped.
                    val nestedQuantifier = Regex("""\([^)]*[+*{][^)]*\)[+*{]""")
                    val hasBackReference = Regex("""\\[1-9]""").containsMatchIn(pattern)
                    require(!nestedQuantifier.containsMatchIn(pattern) && !hasBackReference) {
                        "$path uses a potentially unsafe regular expression."
                    }
                    if (value.length <= MAX_PATTERN_INPUT_LENGTH &&
                        pattern.length <= MAX_PATTERN_LENGTH &&
                        !pattern.contains("(?") && !pattern.contains("|") &&
                        !pattern.contains("(") && !pattern.contains(")")) {
                        val matches = runCatching { Regex(pattern).containsMatchIn(value) }
                            .getOrElse { throw IllegalArgumentException("$path has an invalid required-format pattern.", it) }
                        require(matches) { "$path does not match the required format" }
                    }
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

    private const val MAX_ARGUMENT_BYTES = 64 * 1024
    private const val MAX_SCHEMA_DEPTH = 16
    private const val MAX_OBJECT_PROPERTIES = 256
    private const val MAX_ARRAY_ITEMS = 256
    private const val MAX_STRING_LENGTH = 32_768
    private const val MAX_PATTERN_INPUT_LENGTH = 4_096
    private const val MAX_PATTERN_LENGTH = 128
}
