package com.cndrih.oreshnik.tools

import android.net.Uri
import com.cndrih.oreshnik.mcp.McpAccountStore
import com.cndrih.oreshnik.mcp.McpProfileStore
import com.cndrih.oreshnik.mcp.McpServerProfile
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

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
        description = "Create, read, update or delete saved MCP server profile metadata. Cannot create accounts, write credentials, connect or enable a server, alter approval policy, or invoke remote MCP functions.",
        permissionLabel = "Manage MCP/plugin profile metadata"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val args = request.arguments
        return runCatching {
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
                    val name = args["name"]?.trim().orEmpty()
                    val endpoint = normalizeEndpoint(args["endpoint"].orEmpty())
                    require(name.isNotBlank() && name.length <= 100) { "A connector name of 1–100 characters is required." }
                    require(isSafeEndpoint(endpoint)) { "Use a valid HTTPS MCP endpoint. Plain HTTP and credential-bearing URLs are not accepted." }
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
                    ToolResult(true, "Created a disabled MCP profile. Add credentials if required and connect it manually from the MCP section.\n" + toJson(profile))
                }
                "update" -> {
                    val current = find(args) ?: return ToolResult(false, "MCP profile not found.", "not_found")
                    val name = args["name"]?.trim()?.takeIf { it.isNotBlank() } ?: current.name
                    val endpoint = args["endpoint"]?.trim()?.takeIf { it.isNotBlank() }?.let(::normalizeEndpoint) ?: current.endpoint
                    require(name.length <= 100) { "Connector names must be 100 characters or fewer." }
                    require(isSafeEndpoint(endpoint)) { "Use a valid HTTPS MCP endpoint. Plain HTTP and credential-bearing URLs are not accepted." }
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
        }.getOrElse { error ->
            ToolResult(false, error.message ?: "MCP profile operation failed.", "validation_failed")
        }
    }

    private fun find(args: Map<String, String>): McpServerProfile? {
        val id = args["profile_id"]?.trim().orEmpty()
        val name = args["name"]?.trim().orEmpty()
        return profiles.list().firstOrNull {
            (id.isNotBlank() && it.id == id) || (name.isNotBlank() && it.name.equals(name, true))
        }
    }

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
