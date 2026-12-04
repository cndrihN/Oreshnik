package com.cndrih.oreshnik.mcp

import com.cndrih.oreshnik.AppFileLogger
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.sse.SSE
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_PROTOCOL_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Transparent transport decorator that records the exact protocol version selected by the server.
 * The SDK 0.10 Streamable HTTP transport exposes a mutable protocolVersion but does not assign it
 * itself; observing the typed InitializeResult lets us set it before notifications/initialized.
 */
private class NegotiatedProtocolTransport(
    private val delegate: StreamableHttpClientTransport
) : Transport {
    override suspend fun start() = delegate.start()
    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) =
        delegate.send(message, options)
    override suspend fun close() = delegate.close()
    override fun onClose(block: () -> Unit) = delegate.onClose(block)
    override fun onError(block: (Throwable) -> Unit) = delegate.onError(block)
    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) {
        delegate.onMessage { message ->
            if (message is JSONRPCResponse) {
                (message.result as? InitializeResult)?.let { delegate.protocolVersion = it.protocolVersion }
            }
            block(message)
        }
    }
}

/**
 * Process-scoped MCP Kotlin SDK connection manager.
 * One SDK Client/Streamable HTTP transport is held per connected account so sessions and SSE
 * lifecycle survive Activity recreation. Refreshed credentials replace only that account's client.
 */
class McpSdkConnectionManager {
    private data class ActiveConnection(
        val endpoint: String,
        val headersFingerprint: String,
        val protocolVersion: String,
        val http: HttpClient,
        val transport: StreamableHttpClientTransport,
        val client: Client,
        val tools: List<McpRemoteTool>
    )

    private val connections = ConcurrentHashMap<String, ActiveConnection>()
    private val accountLocks = ConcurrentHashMap<String, Mutex>()

    suspend fun connect(
        accountId: String,
        profile: McpServerProfile,
        requestHeaders: Map<String, String>
    ): McpConnectionResult = withAccountLock(accountId) {
        connectLocked(accountId, profile, requestHeaders)
    }

    suspend fun callTool(
        accountId: String,
        profile: McpServerProfile,
        requestHeaders: Map<String, String>,
        toolName: String,
        arguments: JSONObject,
        suppliedSchema: JSONObject
    ): JSONObject = withAccountLock(accountId) {
        require(toolName.isNotBlank()) { "MCP tool name cannot be blank." }
        val active = ensureConnectionLocked(accountId, profile, requestHeaders)
        val activeTool = active.tools.firstOrNull { it.name == toolName }
            ?: throw IllegalStateException("MCP server no longer advertises '$toolName'. Reconnect the account and retry.")
        McpToolArgumentValidator.validateArguments(
            arguments,
            if (activeTool.inputSchema.length() > 0) activeTool.inputSchema else suppliedSchema
        )

        val callStartedAt = android.os.SystemClock.elapsedRealtime()
        val argumentKeys = arguments.keys().asSequence().toList().sorted().joinToString(",").take(400)
        AppFileLogger.functionEvent("McpTool", toolName, "START", "account=${accountId.take(8)} argumentKeys=[$argumentKeys]")
        try {
            val result = invokeTool(active.client, toolName, arguments)
            AppFileLogger.functionEvent("McpTool", toolName, "SUCCESS",
                "account=${accountId.take(8)} durationMs=${(android.os.SystemClock.elapsedRealtime() - callStartedAt).coerceAtLeast(0L)} resultChars=${result.toString().length}")
            result
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) {
                AppFileLogger.functionEvent("McpTool", toolName, "CANCELLED",
                    "account=${accountId.take(8)} durationMs=${(android.os.SystemClock.elapsedRealtime() - callStartedAt).coerceAtLeast(0L)}")
                throw error
            }
            if (error !is StreamableHttpError || !isExplicitExpiredSession(error)) {
                AppFileLogger.error("McpTool", "MCP tool call failed account=${accountId.take(8)} tool=$toolName", error)
                throw error
            }
            AppFileLogger.warn("McpSdk", "Explicitly expired MCP session; reconnecting account=" + accountId.take(8))
            val renewed = connectLocked(accountId, profile, requestHeaders)
            val renewedTool = renewed.tools.firstOrNull { it.name == toolName }
                ?: throw IllegalStateException("MCP session renewed, but the server no longer advertises '$toolName'.")
            McpToolArgumentValidator.validateArguments(arguments, renewedTool.inputSchema)
            try {
                val result = invokeTool(connections.getValue(accountId).client, toolName, arguments)
                AppFileLogger.functionEvent("McpTool", toolName, "SUCCESS_AFTER_RECONNECT",
                    "account=${accountId.take(8)} durationMs=${(android.os.SystemClock.elapsedRealtime() - callStartedAt).coerceAtLeast(0L)}")
                result
            } catch (retryError: Throwable) {
                if (retryError !is kotlinx.coroutines.CancellationException) {
                    AppFileLogger.error("McpTool", "MCP tool retry after session reconnect failed account=${accountId.take(8)} tool=$toolName", retryError)
                }
                throw retryError
            }
        }
    }

    fun sessionId(accountId: String): String? = connections[accountId]?.transport?.sessionId

    fun protocolVersion(accountId: String): String? = connections[accountId]?.protocolVersion

    fun connectedTools(accountId: String): List<McpRemoteTool> = connections[accountId]?.tools.orEmpty()

    suspend fun disconnect(accountId: String) = withAccountLock(accountId) {
        connections.remove(accountId)?.let { closeConnection(it, terminate = true) }
        AppFileLogger.info("McpSdk", "Disconnected account=" + accountId.take(8))
    }

    suspend fun disconnectAll() {
        connections.keys.toList().forEach { disconnect(it) }
    }

    private suspend fun ensureConnectionLocked(
        accountId: String,
        profile: McpServerProfile,
        requestHeaders: Map<String, String>
    ): ActiveConnection {
        val fingerprint = fingerprint(requestHeaders)
        val current = connections[accountId]
        if (current != null && current.endpoint == profile.endpoint && current.headersFingerprint == fingerprint) {
            return current
        }
        connectLocked(accountId, profile, requestHeaders)
        return connections[accountId] ?: error("MCP connection was not retained after connect.")
    }

    private suspend fun connectLocked(
        accountId: String,
        profile: McpServerProfile,
        requestHeaders: Map<String, String>
    ): McpConnectionResult {
        require(accountId.isNotBlank()) { "MCP account ID cannot be blank." }
        require(profile.enabled) { "Enable this MCP server profile before connecting." }
        require(profile.transport == "streamable_http") {
            "The Kotlin SDK connection currently supports Streamable HTTP profiles."
        }
        require(profile.endpoint.startsWith("https://", ignoreCase = true)) {
            "MCP server connections require HTTPS."
        }
        validateHeaders(requestHeaders)

        connections.remove(accountId)?.let { closeConnection(it, terminate = true) }

        // OkHttp's Android platform adapter uses Android's hostname-aware trust-manager
        // integration. Ktor CIO can call the hostname-unaware X509TrustManager overload,
        // which Android correctly rejects when this app has per-domain network-security rules.
        // The OkHttp engine also advertises SSECapability, required by Streamable HTTP sessions.
        val http = HttpClient(OkHttp) {
            install(SSE)
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000
                requestTimeoutMillis = 60_000
                socketTimeoutMillis = 60_000
            }
            followRedirects = false
            expectSuccess = false
            engine {
                config {
                    // Never forward connector credentials to a redirect target.
                    followRedirects(false)
                    followSslRedirects(false)
                }
            }
        }
        val transport = StreamableHttpClientTransport(
            client = http,
            url = profile.endpoint,
            requestBuilder = {
                requestHeaders.forEach { (name, value) -> headers.append(name, value) }
            }
        )
        val client = Client(
            clientInfo = Implementation(name = "Oreshnik Android", version = "0.1.1")
        )

        try {
            val endpointHost = profile.endpoint.substringAfter("://").substringBefore('/')
            AppFileLogger.info("McpSdk", "Starting SDK handshake account=" + accountId.take(8) +
                " endpointHost=" + endpointHost + " httpEngine=OkHttp hostnameAwareTls=true")
            // Intercept the SDK's typed InitializeResult so the transport uses the actual
            // server-selected protocol version before it sends notifications/initialized.
            client.connect(NegotiatedProtocolTransport(transport))
            val negotiatedVersion = transport.protocolVersion ?: LATEST_PROTOCOL_VERSION
            val discovered = discoverAllTools(client)
            val sessionId = transport.sessionId
            require(sessionId == null || (sessionId.length in 1..MAX_SESSION_ID_CHARS &&
                sessionId.none { it.code < 0x20 || it.code == 0x7f })) {
                "MCP server returned an invalid session identifier."
            }
            connections[accountId] = ActiveConnection(
                endpoint = profile.endpoint,
                headersFingerprint = fingerprint(requestHeaders),
                protocolVersion = negotiatedVersion,
                http = http,
                transport = transport,
                client = client,
                tools = discovered
            )
            AppFileLogger.info("McpSdk", "Connected account=" + accountId.take(8) +
                " server=" + client.serverVersion?.name.orEmpty().take(80) +
                " protocol=" + negotiatedVersion +
                " tools=" + discovered.size + " sessionPresent=" + (sessionId != null))
            return McpConnectionResult(
                serverName = client.serverVersion?.name.orEmpty().take(128),
                protocolVersion = negotiatedVersion,
                tools = discovered,
                sessionId = sessionId
            )
        } catch (error: Throwable) {
            runCatching { client.close() }
            runCatching { http.close() }
            // Activity/process shutdown cancels in-flight handshakes normally; do not report cancellation as a server failure.
            if (error is kotlinx.coroutines.CancellationException) throw error
            AppFileLogger.error("McpSdk", "SDK connection failed for account=" + accountId.take(8), error)
            throw error
        }
    }

    private suspend fun discoverAllTools(client: Client): List<McpRemoteTool> {
        val discovered = LinkedHashMap<String, McpRemoteTool>()
        var cursor: String? = null
        var pageCount = 0
        var totalSchemaBytes = 0
        do {
            check(++pageCount <= MAX_TOOL_PAGES) {
                "MCP server exceeded the $MAX_TOOL_PAGES-page tools/list safety limit."
            }
            val page = client.listTools(
                ListToolsRequest(params = cursor?.let { PaginatedRequestParams(cursor = it) })
            )
            for (tool in page.tools) {
                val name = tool.name.trim()
                require(name.isNotEmpty() && name.length <= 128) {
                    "MCP server advertised a tool name outside the 1-128 character limit."
                }
                require(!discovered.containsKey(name)) { "MCP server advertised duplicate tool name '$name'." }
                check(discovered.size < MAX_DISCOVERED_TOOLS) {
                    "MCP server exceeded the $MAX_DISCOVERED_TOOLS-tool discovery safety limit."
                }
                val schemaJson = McpJson.encodeToString(ToolSchema.serializer(), tool.inputSchema)
                val schemaBytes = schemaJson.toByteArray(Charsets.UTF_8).size
                require(schemaBytes <= MAX_SCHEMA_BYTES) { "MCP tool '$name' has a schema larger than 32 KB." }
                totalSchemaBytes += schemaBytes
                require(totalSchemaBytes <= MAX_TOTAL_SCHEMA_BYTES) {
                    "MCP server exceeded the 512 KB total tool-schema safety limit."
                }
                val annotations = JSONObject().apply {
                    tool.annotations?.title?.let { put("title", it) }
                    tool.annotations?.readOnlyHint?.let { put("readOnlyHint", it) }
                    tool.annotations?.destructiveHint?.let { put("destructiveHint", it) }
                    tool.annotations?.idempotentHint?.let { put("idempotentHint", it) }
                    tool.annotations?.openWorldHint?.let { put("openWorldHint", it) }
                }
                discovered[name] = McpRemoteTool(
                    name = name,
                    description = (tool.description ?: tool.title.orEmpty()).take(2_000),
                    inputSchema = JSONObject(schemaJson),
                    annotations = annotations
                )
            }
            cursor = page.nextCursor?.takeIf { it.isNotBlank() }
            require(cursor == null || cursor.length <= MAX_CURSOR_CHARS) {
                "MCP server returned an oversized tools/list cursor."
            }
        } while (cursor != null)
        return discovered.values.toList()
    }

    private suspend fun invokeTool(client: Client, toolName: String, arguments: JSONObject): JSONObject {
        val jsonArguments = McpJson.parseToJsonElement(arguments.toString()).jsonObject
        val result = client.callTool(
            CallToolRequest(CallToolRequestParams(name = toolName, arguments = jsonArguments))
        )
        val encoded = McpJson.encodeToString(CallToolResult.serializer(), result)
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_RESULT_BYTES) {
            "MCP tool result exceeds the 512 KB response safety limit."
        }
        return JSONObject(encoded)
    }

    private fun validateHeaders(headers: Map<String, String>) {
        val reserved = setOf(
            "host", "content-length", "connection", "accept", "content-type",
            "mcp-protocol-version", "mcp-session-id", "last-event-id"
        )
        headers.forEach { (name, value) ->
            require(name.isNotBlank() && name.none { it <= ' ' || it == ':' }) { "Invalid MCP HTTP header name." }
            require(name.lowercase() !in reserved) { "MCP HTTP header '$name' is reserved and cannot be overridden." }
            require(value.none { it == '\r' || it == '\n' }) { "MCP HTTP header values cannot contain new lines." }
        }
    }

    private fun fingerprint(headers: Map<String, String>): String {
        val canonical = headers.toSortedMap(String.CASE_INSENSITIVE_ORDER)
            .entries.joinToString("\n") { it.key.lowercase() + ":" + it.value }
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun isExplicitExpiredSession(error: StreamableHttpError): Boolean {
        if (error.code != 404 && error.code != 410) return false
        val detail = error.message.orEmpty()
        return detail.contains("session not found", ignoreCase = true) ||
            detail.contains("session expired", ignoreCase = true) ||
            detail.contains("invalid session", ignoreCase = true)
    }

    private suspend fun closeConnection(connection: ActiveConnection, terminate: Boolean) {
        if (terminate) {
            runCatching { connection.transport.terminateSession() }
                .onFailure { AppFileLogger.warn("McpSdk", "Remote session termination was not accepted.") }
        }
        runCatching { connection.client.close() }
            .onFailure { AppFileLogger.warn("McpSdk", "SDK client close reported an error.", it) }
        runCatching { connection.http.close() }
    }

    private suspend fun <T> withAccountLock(accountId: String, block: suspend () -> T): T {
        val mutex = accountLocks.computeIfAbsent(accountId) { Mutex() }
        mutex.lock()
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }

    private companion object {
        const val MAX_SESSION_ID_CHARS = 2_048
        const val MAX_TOOL_PAGES = 32
        const val MAX_DISCOVERED_TOOLS = 256
        const val MAX_SCHEMA_BYTES = 32 * 1024
        const val MAX_TOTAL_SCHEMA_BYTES = 512 * 1024
        const val MAX_CURSOR_CHARS = 1_024
        const val MAX_RESULT_BYTES = 512 * 1024
    }
}
