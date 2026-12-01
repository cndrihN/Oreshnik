package com.cndrih.oreshnik.mcp

/** Display metadata for a built-in connector (shown on the connector details screen). */
data class McpConnectorInfo(
    val author: String,
    val category: String,
    val signIn: String,
    val docsUrl: String,
    val note: String? = null,
    val description: String = "",
    val supportUrl: String? = null,
    val privacyUrl: String? = null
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
            McpConnectorInfo(
                author = "GitHub", category = "Developer tools", signIn = "Sign in with GitHub",
                docsUrl = "https://github.com/github/github-mcp-server",
                description = "Search repositories, review code, manage issues and work with pull requests.",
                note = "Continue to GitHub to approve Oreshnik. GitHub Device Flow requires an OAuth App client ID with Device Flow enabled. Fine-grained tokens remain available as an advanced option.",
                supportUrl = "https://support.github.com/", privacyUrl = "https://docs.github.com/en/site-policy/privacy-policies/github-privacy-statement"
            )),
        entry("gmail", "Gmail", "https://gmailmcp.googleapis.com/mcp/v1",
            McpConnectorInfo(
                author = "Google", category = "Communication", signIn = "Sign in with Google",
                docsUrl = "https://developers.google.com/workspace/guides/configure-mcp-servers",
                description = "Search, read and work with your Gmail messages using your Google account.",
                note = "Sign-in uses Google's native Android account chooser. In Google Cloud, create an Android OAuth client for package com.cndrih.oreshnik and the SHA-1 fingerprint of the signing certificate used for this APK, enable 'Use this client for an AI-powered agent', and enable the Gmail API. Oreshnik never asks for your Google password or a client secret; Google handles account selection and consent.",
                supportUrl = "https://support.google.com/mail/", privacyUrl = "https://policies.google.com/privacy"
            )),
        entry("gdrive", "Google Drive", "https://drivemcp.googleapis.com/mcp/v1",
            McpConnectorInfo(
                author = "Google", category = "Storage", signIn = "Sign in with Google",
                docsUrl = "https://developers.google.com/workspace/drive/api/guides/configure-mcp-server",
                description = "Search, read and upload files from your Google Drive.",
                note = "Sign-in uses Google's native Android account chooser. In Google Cloud, create an Android OAuth client for package com.cndrih.oreshnik and the SHA-1 fingerprint of the signing certificate used for this APK, enable 'Use this client for an AI-powered agent', and enable the Drive API. Oreshnik never asks for your Google password or a client secret; Google handles account selection and consent.",
                supportUrl = "https://support.google.com/drive/", privacyUrl = "https://policies.google.com/privacy"
            )),
        entry("linkedin", "LinkedIn", "",
            McpConnectorInfo(
                author = "LinkedIn", category = "Social", signIn = "Provider sign-in",
                docsUrl = "https://learn.microsoft.com/linkedin/",
                description = "Connect a trusted LinkedIn MCP server to work with your professional network.",
                note = "LinkedIn does not currently publish a public hosted MCP endpoint. Add the HTTPS endpoint from the LinkedIn MCP provider you trust.",
                supportUrl = "https://www.linkedin.com/help/linkedin", privacyUrl = "https://www.linkedin.com/legal/privacy-policy"
            )),
        entry("composio", "Composio", "https://connect.composio.dev/mcp",
            McpConnectorInfo(
                author = "Composio", category = "Automation", signIn = "Composio API key",
                docsUrl = "https://docs.composio.dev/docs/composio-connect",
                description = "Connect account actions through Composio's integration platform.",
                note = "Composio MCP currently authenticates this endpoint with a Composio API key. Paste the key in the advanced credentials section; provider account authorization happens in Composio.",
                supportUrl = "https://support.composio.dev/", privacyUrl = "https://composio.dev/privacy"
            )),
        entry("dropbox", "Dropbox", "https://mcp.dropbox.com/mcp",
            McpConnectorInfo(
                author = "Dropbox", category = "Storage", signIn = "Sign in with Dropbox",
                docsUrl = "https://help.dropbox.com/integrations/connect-dropbox-mcp-server",
                description = "Search and access files in your Dropbox account.",
                note = "Dropbox uses OAuth sign-in for approved MCP clients. Oreshnik will attempt the advertised OAuth registration flow; Dropbox currently restricts dynamic registration to supported clients, so the provider may require Oreshnik to be allowlisted.",
                supportUrl = "https://help.dropbox.com/", privacyUrl = "https://www.dropbox.com/privacy"
            )),
        entry("figma", "Figma", "https://mcp.figma.com/mcp",
            McpConnectorInfo(
                author = "Figma", category = "Design", signIn = "Sign in with Figma",
                docsUrl = "https://developers.figma.com/docs/figma-mcp-server/remote-server-installation/",
                description = "Read design context and collaborate with Figma through the remote MCP server.",
                note = "Figma opens its own account authorization page. Its hosted MCP currently accepts clients listed in the Figma MCP catalog; new MCP clients must request access from Figma before OAuth sign-in can complete.",
                supportUrl = "https://help.figma.com/", privacyUrl = "https://www.figma.com/legal/privacy/"
            ))
    )

    private fun entry(key: String, name: String, url: String, info: McpConnectorInfo) =
        Entry(McpServerProfile(id = PREFIX + key, name = name, endpoint = url, enabled = false, requiresApproval = true), info)

    fun infoFor(profileId: String): McpConnectorInfo? = entries.firstOrNull { it.profile.id == profileId }?.info
}
