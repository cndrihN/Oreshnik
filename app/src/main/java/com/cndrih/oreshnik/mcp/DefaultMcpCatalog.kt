package com.cndrih.oreshnik.mcp

/** Display metadata for a built-in connector (shown on the connector details screen). */
data class McpConnectorInfo(
    val author: String,
    val category: String,
    val signIn: String,
    val docsUrl: String,
    val note: String? = null
)

/**
 * Built-in MCP connectors seeded on first launch. They are saved DISABLED and require approval for every
 * remote tool call, so nothing connects until the user enables a server and (where needed) adds a token.
 */
object DefaultMcpCatalog {
    private const val PREFIX = "default-"

    data class Entry(val profile: McpServerProfile, val info: McpConnectorInfo)

    val entries: List<Entry> = listOf(
        entry("github", "GitHub", "https://api.githubcopilot.com/mcp/",
            McpConnectorInfo("GitHub", "Developer tools", "Token required",
                "https://github.com/github/github-mcp-server",
                "Use GitHub OAuth App Device Flow with your own client ID and Device Flow enabled, or paste a fine-grained GitHub token as bearer authentication.")),
        entry("gmail", "Gmail", "https://gmailmcp.googleapis.com/mcp/v1",
            McpConnectorInfo("Google", "Communication", "Required",
                "https://developers.google.com/workspace/guides/configure-mcp-servers",
                "Use the OAuth 2.1 account flow with a Google Cloud client configured for an AI-powered agent, or paste a valid access token as bearer authentication.")),
        entry("gdrive", "Google Drive", "https://drivemcp.googleapis.com/mcp/v1",
            McpConnectorInfo("Google", "Storage", "Required",
                "https://developers.google.com/workspace/drive/api/reference/mcp",
                "Use the OAuth 2.1 account flow with a Google Cloud client marked for an AI-powered agent, or paste a valid access token as bearer authentication.")),
        entry("linkedin", "LinkedIn", "",
            McpConnectorInfo("LinkedIn", "Social", "Required",
                "https://learn.microsoft.com/linkedin/",
                "LinkedIn has no public hosted MCP endpoint. Tap Edit and paste the HTTPS endpoint of the LinkedIn MCP server you use.")),
        entry("composio", "Composio", "https://connect.composio.dev/mcp",
            McpConnectorInfo("Composio", "Automation", "Token required",
                "https://docs.composio.dev/docs/composio-connect",
                "Use your Composio consumer API key as the bearer token.")),
        entry("dropbox", "Dropbox", "https://mcp.dropbox.com/mcp",
            McpConnectorInfo("Dropbox", "Storage", "Required",
                "https://help.dropbox.com/integrations/connect-dropbox-mcp-server",
                "Use a Dropbox access token as the bearer token.")),
        entry("figma", "Figma", "https://mcp.figma.com/mcp",
            McpConnectorInfo("Figma", "Design", "Required",
                "https://help.figma.com/hc/en-us/articles/32132100833559",
                "Use a Figma access token as the bearer token."))
    )

    private fun entry(key: String, name: String, url: String, info: McpConnectorInfo) =
        Entry(McpServerProfile(id = PREFIX + key, name = name, endpoint = url, enabled = false, requiresApproval = true), info)

    fun infoFor(profileId: String): McpConnectorInfo? = entries.firstOrNull { it.profile.id == profileId }?.info
}
