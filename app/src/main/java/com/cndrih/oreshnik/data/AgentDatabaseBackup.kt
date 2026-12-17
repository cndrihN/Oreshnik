package com.cndrih.oreshnik.data

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import com.cndrih.oreshnik.mcp.McpProfileStore
import com.cndrih.oreshnik.mcp.McpServerProfile
import com.cndrih.oreshnik.mcp.isValidMcpServerProfile

/**
 * Portable, versioned backup for local agent history.
 *
 * Deliberately excludes provider credentials, MCP secrets, permissions and other settings.
 * Import validates the complete document before replacing any database rows.
 */
class AgentDatabaseBackup(
    private val database: AgentDatabase,
    private val mirror: RoomStoreMirror,
    private val context: Context? = null,
    private val extras: MessageExtrasStore? = null,
    private val protectedAttachmentPaths: Collection<String> = emptyList()
) {
    companion object {
        const val FORMAT = "aicn.database-backup"
        const val VERSION = 2
        const val MAX_BACKUP_CHARS = 20_000_000
        private const val MAX_SESSIONS = 10_000
        private const val MAX_TASKS = 10_000
        private const val MAX_MESSAGES = 200_000
        private const val MAX_MESSAGE_CHARS = 1_048_576
        private const val EXTRAS_BUDGET_CHARS = 8_000_000L
    }

    suspend fun exportJson(): String {
        mirror.flush()
        val dao = database.dataDao()
        val sessions = dao.sessions()
        val taskCount = dao.taskRunCount()
        require(taskCount <= MAX_TASKS) {
            "Database contains " + taskCount + " task runs; export supports at most " + MAX_TASKS +
                ". Archive older task history before exporting."
        }
        val tasks = dao.taskRuns(MAX_TASKS)
        val messages = dao.allMessages()
        require(sessions.size <= MAX_SESSIONS && messages.size <= MAX_MESSAGES) {
            "Database exceeds the supported backup limits"
        }
        require(messages.all { it.content.length <= MAX_MESSAGE_CHARS }) {
            "A conversation message exceeds the " + MAX_MESSAGE_CHARS + "-character backup limit"
        }
        require(messages.all { BackupMessageRolePolicy.isAllowed(it.role) }) {
            "Database contains a message role that this backup version cannot restore"
        }
        require(messages.groupingBy { it.sessionId }.eachCount().values.all {
            it <= ConversationSessionStore.MAX_MESSAGES
        }) {
            "A conversation exceeds the ${ConversationSessionStore.MAX_MESSAGES}-message backup limit"
        }
        val sessionArray = JSONArray().apply {
            sessions.forEach { row ->
                put(JSONObject()
                    .put("id", row.id).put("title", row.title).put("agentId", row.agentId)
                    .put("createdAt", row.createdAt).put("updatedAt", row.updatedAt)
                    .put("payloadJson", row.payloadJson))
            }
        }
        val taskArray = JSONArray().apply {
            tasks.forEach { row ->
                put(JSONObject()
                    .put("id", row.id).put("status", row.status).put("startedAt", row.startedAt)
                    .put("finishedAt", row.finishedAt).put("payloadJson", row.payloadJson))
            }
        }
        val messageArray = JSONArray().apply {
            messages.forEach { row ->
                put(JSONObject()
                    .put("sessionId", row.sessionId).put("position", row.position)
                    .put("role", row.role).put("content", row.content).put("createdAt", row.createdAt))
            }
        }
        val data = JSONObject()
            .put("sessions", sessionArray)
            .put("tasks", taskArray)
            .put("messages", messageArray)
        context?.let { app ->
            val providers = ProviderProfileStore(app)
            val providerArray = JSONArray().apply {
                providers.list().forEach { profile ->
                    put(JSONObject().put("id", profile.id).put("name", profile.name)
                        .put("baseUrl", profile.baseUrl).put("model", profile.model)
                        .put("fallbackModels", profile.fallbackModels).put("reasoningEffort", profile.reasoningEffort))
                }
            }
            val mcpArray = JSONArray().apply {
                McpProfileStore(app).list().forEach { profile ->
                    put(JSONObject().put("id", profile.id).put("name", profile.name)
                        .put("endpoint", profile.endpoint).put("transport", profile.transport)
                        .put("enabled", profile.enabled).put("requiresApproval", profile.requiresApproval)
                        .put("protocolVersion", profile.protocolVersion))
                }
            }
            data.put("providerProfiles", providerArray)
                .put("activeProviderId", providers.activeId())
                .put("mcpProfiles", mcpArray)
        }
        // Per-message extras: thinking steps, thumbs feedback and attachments (small files embedded). Optional section,
        // so older backups still restore and older apps ignore it.
        if (context != null && extras != null) {
            val budget = ExtrasPortability.Budget(EXTRAS_BUDGET_CHARS)
            val extrasArray = JSONArray()
            messages.forEach { row ->
                ExtrasPortability.export(context, extras, row.sessionId, row.role, row.createdAt, budget)?.let { extrasArray.put(it) }
            }
            data.put("extras", extrasArray)
        }
        val canonical = data.toString()
        val exported = JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("createdAt", System.currentTimeMillis())
            // This hash detects accidental corruption only; it does not authenticate the source.
            .put("sha256", sha256(canonical))
            .put("data", data)
            .toString(2)
        require(exported.length <= MAX_BACKUP_CHARS) {
            "Generated backup exceeds the " + MAX_BACKUP_CHARS + "-character limit. Export a smaller history or remove oversized attachments."
        }
        return exported
    }

    suspend fun restoreJson(raw: String, allowProfileEndpointChanges: Boolean = false): RestoreReport {
        mirror.flush()
        require(raw.length in 1..MAX_BACKUP_CHARS) { "Backup file is empty or exceeds the 20 MB limit" }
        val root = JSONObject(raw)
        require(root.optString("format") == FORMAT) { "This is not an AI-CN database backup" }
        val backupVersion = root.optInt("version", -1)
        require(backupVersion in 1..VERSION) { "Unsupported backup version" }
        val data = root.optJSONObject("data") ?: error("Backup data section is missing")
        val suppliedHash = root.optString("sha256")
        require(suppliedHash.isNotBlank() && suppliedHash.equals(sha256(data.toString()), ignoreCase = true)) {
            "Backup integrity check failed (SHA-256 mismatch)"
        }

        val sessionArray = data.optJSONArray("sessions") ?: error("Backup sessions are missing")
        val taskArray = data.optJSONArray("tasks") ?: error("Backup tasks are missing")
        val messageArray = data.optJSONArray("messages") ?: error("Backup messages are missing")
        require(sessionArray.length() <= MAX_SESSIONS) { "Backup contains too many conversations" }
        require(taskArray.length() <= MAX_TASKS) { "Backup contains too many task records" }
        require(messageArray.length() <= MAX_MESSAGES) { "Backup contains too many messages" }

        val sessions = (0 until sessionArray.length()).map { index ->
            val item = sessionArray.getJSONObject(index)
            val payload = item.getString("payloadJson")
            val parsed = JSONObject(payload)
            val id = item.getString("id")
            require(id.isNotBlank() && parsed.optString("id") == id) { "Invalid conversation record at index $index" }
            ConversationSessionEntity(
                id = id, title = item.optString("title"), agentId = item.optString("agentId"),
                createdAt = item.optLong("createdAt"), updatedAt = item.optLong("updatedAt"),
                payloadJson = payload
            )
        }
        require(sessions.map { it.id }.distinct().size == sessions.size) { "Backup contains duplicate conversation IDs" }
        val sessionIds = sessions.map { it.id }.toSet()

        val tasks = (0 until taskArray.length()).map { index ->
            val item = taskArray.getJSONObject(index)
            val payload = item.getString("payloadJson")
            val parsed = JSONObject(payload)
            val id = item.getString("id")
            val status = item.optString("status")
            require(id.isNotBlank() && parsed.optString("id") == id) { "Invalid task record at index $index" }
            require(status in setOf("running", "completed", "failed", "cancelled", "unknown")) { "Invalid task status at index $index" }
            TaskRunEntity(id, status, item.optLong("startedAt"), item.optLong("finishedAt"), payload)
        }
        require(tasks.map { it.id }.distinct().size == tasks.size) { "Backup contains duplicate task IDs" }

        val messages = (0 until messageArray.length()).map { index ->
            val item = messageArray.getJSONObject(index)
            val sessionId = item.getString("sessionId")
            val role = item.getString("role")
            val position = item.getInt("position")
            require(sessionId in sessionIds) { "Message references a missing conversation at index $index" }
            require(BackupMessageRolePolicy.isAllowed(role)) { "Invalid message role at index $index" }
            require(position >= 0 && item.optString("content").length <= MAX_MESSAGE_CHARS) { "Invalid message at index $index" }
            ConversationMessageEntity(
                sessionId = sessionId, position = position, role = role,
                content = item.optString("content"), createdAt = item.optLong("createdAt")
            )
        }
        require(messages.groupBy { it.sessionId to it.position }.values.all { it.size == 1 }) {
            "Backup contains duplicate message positions"
        }
        require(messages.groupingBy { it.sessionId }.eachCount().values.all {
            it <= ConversationSessionStore.MAX_MESSAGES
        }) {
            "A backup conversation exceeds the ${ConversationSessionStore.MAX_MESSAGES}-message storage limit"
        }

        val providerProfiles = if (backupVersion >= 2) {
            val array = data.optJSONArray("providerProfiles") ?: JSONArray()
            require(array.length() <= 20) { "Backup contains too many provider profiles" }
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                val id = item.getString("id")
                val baseUrl = item.getString("baseUrl")
                require(id.isNotBlank() && (baseUrl.startsWith("https://") || baseUrl.startsWith("http://"))) {
                    "Invalid provider profile at index $index"
                }
                ProviderProfile(id, item.optString("name", "Provider"), baseUrl, item.optString("model"),
                    item.optString("fallbackModels"), item.optString("reasoningEffort", "medium"))
            }.also { require(it.map { p -> p.id }.distinct().size == it.size) { "Duplicate provider profile IDs" } }
        } else null
        val mcpProfiles = if (backupVersion >= 2) {
            val array = data.optJSONArray("mcpProfiles") ?: JSONArray()
            require(array.length() <= 100) { "Backup contains too many MCP profiles" }
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                val profile = McpServerProfile(
                    item.getString("id"), item.optString("name", "MCP server"), item.getString("endpoint"),
                    item.optString("transport", "streamable_http"), enabled = false,
                    requiresApproval = true, protocolVersion = item.optString("protocolVersion", "2025-03-26")
                )
                require(isValidMcpServerProfile(profile)) {
                    "Invalid MCP profile at index $index: enabled servers need an HTTP(S) endpoint"
                }
                profile
            }.also { require(it.map { p -> p.id }.distinct().size == it.size) { "Duplicate MCP profile IDs" } }
        } else null
        val legacyExtraOwners = messages.groupBy { it.role to it.createdAt }.mapValues { (_, rows) ->
            rows.map { it.sessionId }.distinct().singleOrNull()
        }
        val endpointChanges = mutableListOf<String>()
        if (context != null) {
            val currentProviders = ProviderProfileStore(context).list().associateBy { it.id }
            val currentMcpProfiles = McpProfileStore(context).list().associateBy { it.id }
            providerProfiles?.forEach { incoming ->
                val current = currentProviders[incoming.id]
                if (current != null && normalizeEndpoint(current.baseUrl) != normalizeEndpoint(incoming.baseUrl)) {
                    endpointChanges += "Provider profile ID " + incoming.id + " ('" + incoming.name + "'): " + current.baseUrl + " → " + incoming.baseUrl
                }
            }
            mcpProfiles?.forEach { incoming ->
                val current = currentMcpProfiles[incoming.id]
                if (current != null && normalizeEndpoint(current.endpoint) != normalizeEndpoint(incoming.endpoint)) {
                    endpointChanges += "MCP server '" + incoming.name + "': " + current.endpoint + " → " + incoming.endpoint
                }
            }
        }
        if (endpointChanges.isNotEmpty() && !allowProfileEndpointChanges) {
            throw BackupProfileEndpointChangesRequireConfirmation(endpointChanges.distinct())
        }
        val activeProviderId = data.optString("activeProviderId")
        val extrasArray = data.optJSONArray("extras")
        if (extrasArray != null) {
            require(extrasArray.length() <= MAX_MESSAGES) { "Backup contains too many message extras" }
            for (i in 0 until extrasArray.length()) {
                val item = extrasArray.optJSONObject(i) ?: error("Invalid extras record at index $i")
                ExtrasPortability.validate(item)
                val owner = item.optString("sessionId")
                if (owner.isNotBlank()) require(owner in sessionIds) { "Message extras reference a missing conversation at index $i" }
            }
        }

        val previousAttachmentPaths = if (context != null && extras != null) {
            extras.allFileReferences()
        } else emptyList()

        database.withTransaction {
            val dao = database.dataDao()
            dao.deleteAllSessions()
            dao.deleteAllTasks()
            if (sessions.isNotEmpty()) dao.putSessions(sessions)
            if (tasks.isNotEmpty()) dao.putTasks(tasks)
            if (messages.isNotEmpty()) dao.putMessages(messages)
        }
        if (context != null && providerProfiles != null) {
            ProviderProfileStore(context).replaceAll(providerProfiles, activeProviderId)
            McpProfileStore(context).replaceAll(mcpProfiles.orEmpty())
        }
        // Extras live in SharedPreferences/files, so they are applied after the database transaction succeeds.
        var restoredExtras = 0
        val restoreContext = context
        val restoreExtras = extras
        if (restoreContext != null && restoreExtras != null) {
            val retainedKeys = linkedSetOf<String>()
            if (extrasArray != null) {
                for (i in 0 until extrasArray.length()) {
                    val item = extrasArray.optJSONObject(i) ?: continue
                    val role = item.optString("role")
                    val createdAt = item.optLong("createdAt", Long.MIN_VALUE)
                    val ownerSessionId = item.optString("sessionId").takeIf { it in sessionIds }
                        ?: legacyExtraOwners[role to createdAt]
                        ?: continue
                    if (runCatching {
                        ExtrasPortability.import(restoreContext, restoreExtras, item, sessionIdOverride = ownerSessionId)
                    }.isSuccess) {
                        retainedKeys += restoreExtras.storageKey(ownerSessionId, role, createdAt)
                        restoredExtras++
                    }
                }
            }

            // The DB now contains only imported conversations. Retire their stale extras and
            // delete only attachment/result files that no retained message or pending composer uses.
            restoreExtras.retainSessionRecords(retainedKeys)
            val stillReferenced = restoreExtras.allFileReferences() + protectedAttachmentPaths
            AttachmentCleanupPolicy.unreferencedFiles(
                attachmentDirectory = AttachmentUtils.dir(restoreContext),
                candidatePaths = previousAttachmentPaths,
                referencedPaths = stillReferenced
            ).forEach { file ->
                runCatching { file.delete() }
            }
        }
        return RestoreReport(sessions.size, tasks.size, messages.size, root.optLong("createdAt"), restoredExtras,
            providerProfiles?.size ?: 0, mcpProfiles?.size ?: 0)
    }

    private fun normalizeEndpoint(value: String): String = runCatching {
        val uri = java.net.URI(value.trim())
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase()
        if (scheme.isBlank() || host.isNullOrBlank()) return@runCatching value.trim().trimEnd('/')
        buildString {
            append(scheme).append("://")
            uri.rawUserInfo?.let { append(it).append('@') }
            if (host.contains(':') && !host.startsWith("[")) append('[').append(host).append(']')
            else append(host)
            if (uri.port >= 0) append(':').append(uri.port)
            append(uri.rawPath.orEmpty().trimEnd('/'))
            uri.rawQuery?.let { append('?').append(it) }
            uri.rawFragment?.let { append('#').append(it) }
        }
    }.getOrDefault(value.trim().trimEnd('/'))

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

class BackupProfileEndpointChangesRequireConfirmation(
    val changes: List<String>
) : IllegalStateException(
    "The backup changes existing provider or MCP endpoints. Existing credentials remain attached to profile IDs; trust the new destinations before restoring."
)

data class RestoreReport(
    val conversations: Int,
    val taskRuns: Int,
    val messages: Int,
    val backupCreatedAt: Long,
    val extras: Int = 0,
    val providerProfiles: Int = 0,
    val mcpProfiles: Int = 0
)
