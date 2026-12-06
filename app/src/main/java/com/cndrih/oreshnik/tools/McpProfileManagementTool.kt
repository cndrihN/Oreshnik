package com.cndrih.oreshnik.tools

import android.net.Uri
import com.cndrih.oreshnik.mcp.McpAccountStore
import com.cndrih.oreshnik.mcp.McpProfileStore
import com.cndrih.oreshnik.mcp.McpServerProfile
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Derive a readable profile label from a trusted endpoint when the model omits the optional name.
 * This lets an approved create request with a valid HTTPS endpoint complete without inventing
 * provider metadata or leaving a broken profile draft.
 */
internal fun suggestedMcpProfileName(endpoint: String): String {
    val host = runCatching { java.net.URI(endpoint).host.orEmpty().lowercase() }
        .getOrDefault("")
        .removePrefix("www.")
    if (host.isBlank()) return "MCP connector"
    val labels = host.split('.').filter { it.isNotBlank() }
    val compoundSuffix = listOf("co.uk", "com.au", "co.nz", "co.jp", "com.pg", "co.in")
        .firstOrNull { host.endsWith(".$it") }
    val suffixLabels = if (compoundSuffix == null) 1 else 2
    val serviceLabels = setOf("mcp", "api", "connect", "server", "oauth", "www")
    val candidates = labels.dropLast(suffixLabels).filterNot { it in serviceLabels }
    val selected = candidates.lastOrNull() ?: labels.firstOrNull().orEmpty()
    val readable = selected.split('-', '_')
        .filter { it.isNotBlank() }
        .joinToString(" ") { part -> part.replaceFirstChar { it.uppercase() } }
    return readable.take(100).ifBlank { "MCP connector" }
}

/**
 * Resolve either the displayed profile name or its stable ID from the name field.
 * Some model/provider combinations put the ID in the name field despite the schema
 * describing both alternatives. Accepting that value is unambiguous and keeps the
 * documented get/update/delete workflows recoverable.
 */
internal fun findMcpProfileMatch(
    profiles: List<McpServerProfile>,
    profileId: String,
    nameOrId: String
): McpServerProfile? {
    val id = profileId.trim()
    val name = nameOrId.trim()
    return profiles.firstOrNull { profile ->
        (id.isNotBlank() && profile.id.equals(id, ignoreCase = true)) ||
            (name.isNotBlank() &&
                (profile.name.equals(name, ignoreCase = true) || profile.id.equals(name, ignoreCase = true)))
    }
}

/**
 * Agent CRUD boundary for MCP catalog entries. It manages profile metadata only:
 * no accounts, credentials, connection, enablement, approval policy, or remote calls.
 */
class McpProfileManagementTool(
    private val profiles: McpProfileStore,
    private val accounts: McpAccountStore
) : AgentTool {
    override val descriptor = ToolDescriptor(
        id = "mcp_profile_manager",
        name = "MCP/plugin profile manager",
        description = "Manage saved MCP profile metadata only. Actions: list; get requires profile_id or name; create requires a trusted HTTPS endpoint and accepts name (when name is omitted Oreshnik derives a readable label from the endpoint hostname); update requires profile_id or name; delete requires profile_id or name. Create leaves the profile disabled and unconnected. Cannot create accounts, write credentials, connect or enable a server, alter approval policy, or invoke remote MCP functions.",
        permissionLabel = "Manage MCP/plugin profile metadata"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val args = request.arguments
        return try {
            when (args["action"]?.lowercase()) {
                "list" -> {
                    val json = JSONArray()
                    profiles.list().forEach { json.put(toJson(it)) }
                    ToolResult(true, json.toString())
                }
                "get" -> {
                    val profile = find(args) ?: return ToolResult(false, "MCP profile not found.", "not_found")
                    ToolResult(true, toJson(profile).toString())
                }
                "create" -> {
                    val endpoint = normalizeEndpoint(args["endpoint"].orEmpty())
                    require(isSafeEndpoint(endpoint)) { "Use a valid HTTPS MCP endpoint. Plain HTTP and credential-bearing URLs are not accepted." }
                    val suppliedName = args["name"]?.trim().orEmpty()
                    val name = suppliedName.ifBlank { suggestedMcpProfileName(endpoint) }
                    require(name.isNotBlank() && name.length <= 100) { "Connector names must be 1–100 characters." }
                    val duplicate = profiles.list().firstOrNull {
                        normalizeEndpoint(it.endpoint).equals(endpoint, ignoreCase = true)
                    }
                    if (duplicate != null) {
                        return ToolResult(true, "A profile for this endpoint already exists; no duplicate was created.\n" + toJson(duplicate))
                    }
                    val profile = McpServerProfile(
                        id = "ai-" + UUID.randomUUID().toString(),
                        name = name,
                        endpoint = endpoint,
                        transport = "streamable_http",
                        enabled = false,
                        requiresApproval = true,
                        protocolVersion = "2025-03-26"
                    )
                    profiles.save(profile)
                    ToolResult(true,
                        "Created a disabled MCP profile" +
                            (if (suppliedName.isBlank()) " named from its endpoint hostname. " else ". ") +
                            "Add credentials if required and connect it manually from the MCP section.\n" + toJson(profile))
                }
                "update" -> {
                    val current = find(args) ?: return ToolResult(false, "MCP profile not found.", "not_found")
                    val name = args["name"]?.trim()?.takeIf { it.isNotBlank() } ?: current.name
                    val endpoint = args["endpoint"]?.trim()?.takeIf { it.isNotBlank() }?.let(::normalizeEndpoint) ?: current.endpoint
                    require(name.length <= 100) { "Connector names must be 100 characters or fewer." }
                    require(isSafeEndpoint(endpoint)) { "Use a valid HTTPS MCP endpoint. Plain HTTP and credential-bearing URLs are not accepted." }
                    // Saved accounts contain credentials issued for the current resource origin.
                    // Changing the endpoint while those accounts exist could forward credentials
                    // to an unrelated host. Require a separate profile instead.
                    val endpointChanged = !normalizeEndpoint(current.endpoint).equals(endpoint, ignoreCase = true)
                    val linkedAccounts = if (endpointChanged) accounts.list(current.id) else emptyList()
                    if (endpointChanged && (accounts.hasUnreadableData() || linkedAccounts.isNotEmpty())) {
                        return ToolResult(
                            false,
                            "This profile has saved accounts, so its endpoint cannot be changed. The saved credentials belong to the current server. Create a separate profile for the new endpoint.",
                            "accounts_present"
                        )
                    }
                    val updated = current.copy(name = name, endpoint = endpoint, transport = "streamable_http", requiresApproval = true)
                    profiles.save(updated)
                    ToolResult(true, "Updated MCP profile metadata. Its enabled state and credentials were not changed.\n" + toJson(updated))
                }
                "delete" -> {
                    val current = find(args) ?: return ToolResult(false, "MCP profile not found.", "not_found")
                    if (accounts.list(current.id).isNotEmpty()) {
                        return ToolResult(false, "This profile still has saved accounts. Remove its accounts from the MCP section first; AI profile CRUD never deletes account credentials.", "accounts_present")
                    }
                    profiles.delete(current.id)
                    ToolResult(true, "Deleted MCP profile '${current.name}'. No account credentials were touched.")
                }
                else -> ToolResult(false, "Unsupported action. Use list, get, create, update or delete.", "invalid_action")
            }
        } catch (cancelled: CancellationException) {
            // Never turn coroutine cancellation into a normal tool failure.
            throw cancelled
        } catch (error: IllegalArgumentException) {
            ToolResult(false, error.message ?: "Invalid MCP profile arguments.", "invalid_arguments")
        } catch (error: Exception) {
            // Profile CRUD failures belong to the profile store, not the tool registry.
            // Re-registering this stateless wrapper cannot repair persistent storage failures.
            ToolResult(
                false,
                "Local MCP profile storage failed (${error.javaClass.simpleName}). The registry was not rebuilt and the action was not automatically retried.",
                "profile_operation_failed"
            )
        }
    }

    private fun find(args: Map<String, String>): McpServerProfile? =
        findMcpProfileMatch(
            profiles.list(),
            profileId = args["profile_id"].orEmpty(),
            nameOrId = args["name"].orEmpty()
        )

    private fun normalizeEndpoint(raw: String): String = raw.trim().trimEnd('/')

    private fun isSafeEndpoint(value: String): Boolean = runCatching {
        val uri = Uri.parse(value)
        uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
            uri.userInfo.isNullOrBlank() && uri.fragment.isNullOrBlank() && uri.encodedQuery.isNullOrBlank()
    }.getOrDefault(false)

    private fun toJson(profile: McpServerProfile) = JSONObject()
        .put("id", profile.id)
        .put("name", profile.name)
        .put("endpoint", profile.endpoint)
        .put("transport", profile.transport)
        .put("enabled", profile.enabled)
        .put("requiresApproval", profile.requiresApproval)
        .put("protocolVersion", profile.protocolVersion)
}
