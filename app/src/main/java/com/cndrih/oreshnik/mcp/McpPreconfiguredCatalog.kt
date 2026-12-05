package com.cndrih.oreshnik.mcp

/**
 * Curated provider catalog shown in Oreshnik's Connectors list.
 *
 * A definition describes a server profile only. It never creates an account, picks a default
 * account, or writes a credential. Empty endpoints are intentional for local/stdio projects
 * that must first be hosted behind a trusted HTTPS Streamable HTTP endpoint.
 */
internal data class McpPreconfiguredDefinition(
    val profile: McpServerProfile,
    val description: String,
    val category: String,
    val docsUrl: String,
    val setupNote: String,
    val authenticationNote: String? = null
)

internal object McpPreconfiguredCatalog {
    val definitions: List<McpPreconfiguredDefinition> = listOf(
        McpPreconfiguredDefinition(
            profile = McpServerProfile(
                id = "default-github",
                name = "GitHub",
                endpoint = "https://api.githubcopilot.com/mcp/",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Work with GitHub repositories, files, issues, pull requests, discussions and supported developer workflows through GitHub's hosted MCP server.",
            category = "Developer tools",
            docsUrl = "https://github.com/github/github-mcp-server/blob/main/docs/remote-server.md",
            setupNote = "Official hosted Streamable HTTP endpoint: https://api.githubcopilot.com/mcp/. For remote OAuth, GitHub requires the MCP host application to be configured with a GitHub OAuth App or GitHub App. Choose 'OAuth · registered client ID' and enter the client ID and secret from your app. Register this callback URI exactly: com.cndrih.oreshnik://oauth/callback. A GitHub personal access token is an alternative, but grants the permissions configured on that token.",
            authenticationNote = "The GitHub Device Flow documented for the local stdio server is not the authentication flow for this hosted remote endpoint. Oreshnik uses the remote server's OAuth authorization flow with the OAuth credentials you supply. GitHub organization policies and approved-app restrictions can still limit access. Start with minimum required scopes and keep Oreshnik's tool approval prompts enabled."
        ),
        McpPreconfiguredDefinition(
            profile = McpServerProfile(
                id = "builtin-vercel",
                name = "Vercel",
                endpoint = "https://mcp.vercel.com",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Access Vercel projects, deployments, logs and platform workflows through the hosted Vercel MCP server.",
            category = "Developer tools",
            docsUrl = "https://vercel.com/docs/agent-resources/vercel-mcp",
            setupNote = "Hosted Streamable HTTP endpoint: https://mcp.vercel.com. Public tools may be available without sign-in; account-scoped tools require Vercel authorization.",
            authenticationNote = "Vercel added Client ID Metadata Document (CIMD) support for MCP clients on November 2, 2026. Oreshnik publishes its native OAuth client metadata document at https://cndrihn.github.io/Oreshnik/oauth-client-metadata.json, and Oreshnik selects CIMD automatically when the authorization-server metadata advertises support. Review the Oreshnik client hostname shown on Vercel's consent page before approving access."
        ),
        McpPreconfiguredDefinition(
            profile = McpServerProfile(
                id = "builtin-flowbite-mcp",
                name = "Flowbite MCP",
                endpoint = "",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Flowbite design-system and component guidance for building interfaces with Tailwind CSS and Flowbite.",
            category = "Creative",
            docsUrl = "https://flowbite.com/docs/getting-started/mcp/",
            setupNote = "Flowbite documents a local npx/stdio server and an optional HTTP mode. Oreshnik's Android connector currently accepts remote HTTPS Streamable HTTP only. Run Flowbite MCP on a trusted host, expose its HTTP MCP endpoint through HTTPS, then edit this profile and save that endpoint. The local http://localhost URL is not a remote endpoint Oreshnik can use.",
            authenticationNote = "The Flowbite Figma conversion feature may require a Figma personal access token on the host running Flowbite MCP. Keep that token on the host; do not paste it into an unrelated Oreshnik account."
        ),
        McpPreconfiguredDefinition(
            profile = McpServerProfile(
                id = "default-figma",
                name = "Figma",
                endpoint = "https://mcp.figma.com/mcp",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Connect to Figma's hosted MCP server for design context, files, components and design-to-code workflows.",
            category = "Creative",
            docsUrl = "https://help.figma.com/hc/en-us/articles/32132100833559-Get-started-with-the-Figma-MCP-server",
            setupNote = "Hosted Streamable HTTP endpoint: https://mcp.figma.com/mcp. The hosted server uses Figma OAuth and the mcp:connect scope.",
            authenticationNote = "Figma's hosted MCP accepts clients in its supported MCP catalog. Oreshnik must be approved by Figma before its OAuth client can complete sign-in. Creating a regular Figma REST API OAuth app or changing redirect URIs does not itself grant hosted MCP-client approval."
        ),
        McpPreconfiguredDefinition(
            profile = McpServerProfile(
                id = "default-gdrive",
                name = "Google Drive MCP",
                endpoint = "https://drivemcp.googleapis.com/mcp/v1",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Search, read and manage Google Drive files through Google's Workspace MCP service.",
            category = "Productivity",
            docsUrl = "https://developers.google.com/workspace/drive/api/guides/configure-mcp-server",
            setupNote = "Hosted endpoint: https://drivemcp.googleapis.com/mcp/v1. Google currently documents this service as a Developer Preview. Enable the Drive API and Drive MCP API, configure the OAuth consent screen, and create an Android OAuth client for Oreshnik's package and signing-certificate SHA-1. Select 'Use this client for an AI-powered agent'.",
            authenticationNote = "Google uses Android's account chooser and consent flow. The default scopes are drive.readonly and drive.file; review Google's Developer Preview and scope requirements in the official guide before connecting."
        ),
        McpPreconfiguredDefinition(
            profile = McpServerProfile(
                id = "default-gmail",
                name = "Gmail MCP",
                endpoint = "https://gmailmcp.googleapis.com/mcp/v1",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Search Gmail conversations and use supported message, thread, label and draft tools through Google's Workspace MCP service.",
            category = "Communication",
            docsUrl = "https://developers.google.com/workspace/gmail/api/reference/mcp",
            setupNote = "Hosted endpoint: https://gmailmcp.googleapis.com/mcp/v1. Google currently documents this service as a Developer Preview. Enable the Gmail API and Gmail MCP service, configure OAuth consent, and create an Android OAuth client for Oreshnik's package and signing-certificate SHA-1. Select 'Use this client for an AI-powered agent'.",
            authenticationNote = "Google uses Android's account chooser and consent flow. Oreshnik requests the documented gmail.readonly and gmail.compose scopes by default. Review the consent screen carefully; Gmail MCP supports search/read operations and draft creation, while sensitive actions still require review."
        ),
        McpPreconfiguredDefinition(
            profile = McpServerProfile(
                id = "builtin-youtube-mcp",
                name = "YouTube MCP",
                endpoint = "",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Search YouTube videos, retrieve available transcripts and analyze video content using the bendelpino/youtube-mcp project.",
            category = "Media & entertainment",
            docsUrl = "https://mcpservers.org/servers/bendelpino/youtube-mcp",
            setupNote = "The referenced project documents running a local Python server and integrating it through a command in the MCP client configuration; it requires a YouTube Data API v3 key. It does not publish a hosted HTTPS Streamable HTTP endpoint. Host it behind a trusted Streamable HTTP service with HTTPS, then edit this profile and set the remote endpoint. Do not use a local command or stdio entry as the endpoint.",
            authenticationNote = "Keep the YouTube Data API key on the host that runs the server. Add an Oreshnik account only if the hosted MCP endpoint actually requires authentication."
        ),
        McpPreconfiguredDefinition(
            profile = McpServerProfile(
                id = "default-dropbox",
                name = "Dropbox MCP",
                endpoint = "https://mcp.dropbox.com/mcp",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Connect to Dropbox's hosted MCP service to work with the files and content permitted by your Dropbox account.",
            category = "Productivity",
            docsUrl = "https://help.dropbox.com/integrations/connect-dropbox-mcp-server",
            setupNote = "Hosted Streamable HTTP endpoint: https://mcp.dropbox.com/mcp. Dropbox uses OAuth authorization and dynamic client registration for supported clients.",
            authenticationNote = "Dropbox currently limits dynamic client registration to a trusted set of MCP clients. Oreshnik is not among the clients listed in the supplied guide, so OAuth may be refused until Dropbox enables Oreshnik. Do not reuse another app's client ID or attempt to bypass the provider's allowlist."
        )
    )

    fun get(id: String): McpPreconfiguredDefinition? =
        definitions.firstOrNull { it.profile.id == id }

    fun profiles(): List<McpServerProfile> = definitions.map { it.profile }
}
