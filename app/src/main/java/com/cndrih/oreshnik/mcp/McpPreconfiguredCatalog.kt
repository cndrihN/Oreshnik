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
                id = "default-kaggle",
                name = "Kaggle",
                endpoint = "https://www.kaggle.com/mcp",
                transport = "streamable_http",
                enabled = false,
                requiresApproval = true
            ),
            description = "Search Kaggle datasets, competitions and models; manage notebooks and interactive sessions; inspect notebook results; and use Kaggle's hosted machine-learning resources.",
            category = "Data & analytics",
            docsUrl = "https://www.kaggle.com/docs/mcp",
            setupNote = "Official remote Streamable HTTP endpoint: https://www.kaggle.com/mcp. Kaggle supports OAuth 2.0 and personal-token authentication. For token sign-in, open Kaggle Settings, choose Generate New Token, copy the token (Kaggle documents the token prefix as KGAT), then select Bearer token in Oreshnik. Notebook hardware configuration uses machine_shape; the legacy enable_tpu field is deprecated.",
            authenticationNote = "Kaggle's MCP tools cover notebooks, competitions, datasets and models, with benchmarking tools also documented. The KGAT token grants access associated with your Kaggle account; keep it private and let Oreshnik store it encrypted. Start with tool approvals enabled, especially for notebook execution, competition submissions and other actions that change account data."
        ),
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
            setupNote = "Official hosted Streamable HTTP endpoint: https://api.githubcopilot.com/mcp/. For remote OAuth, GitHub requires the MCP host application to be configured with a GitHub OAuth App or GitHub App. Choose 'OAuth · registered client ID' and enter the client ID and client secret from your app. Register this callback URI exactly: com.cndrih.oreshnik://oauth/callback. A GitHub personal access token is an alternative, but grants the permissions configured on that token.",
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
            setupNote = "Official remote Streamable HTTP endpoint: https://drivemcp.googleapis.com/mcp/v1. In a Google Cloud project, enable the Google Drive API (drive.googleapis.com) and Drive MCP API (drivemcp.googleapis.com). Create an Android OAuth client for package com.cndrih.oreshnik and the signing-certificate SHA-1 used by this APK, and select 'Use this client for an AI-powered agent'. Google's personal-use setup supports Android clients as well as desktop and web clients.",
            authenticationNote = "Oreshnik uses Google's Android account chooser. The default scopes are https://www.googleapis.com/auth/drive.readonly and https://www.googleapis.com/auth/drive.file, matching Google's Drive MCP guide. The OAuth client must be enabled for AI-powered agents; access remains limited by the signed-in user's Drive permissions and the scopes granted."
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
            setupNote = "Official remote Streamable HTTP endpoint: https://gmailmcp.googleapis.com/mcp/v1. Google's alternate self-mode toolset is https://gmailmcp.googleapis.com/mcp/v1self. In a Google Cloud project, enable the Gmail API (gmail.googleapis.com) and Gmail MCP API (gmailmcp.googleapis.com). Create an Android OAuth client for package com.cndrih.oreshnik and the signing-certificate SHA-1 used by this APK, then select 'Use this client for an AI-powered agent'. The app uses Google's Android account chooser.",
            authenticationNote = "Oreshnik requests gmail.readonly, gmail.compose and gmail.modify by default for search/read, draft and message/label management tools. Google documents gmail.settings.basic as additionally required only for create_filter; add https://www.googleapis.com/auth/gmail.settings.basic to the editable scopes field only when you need that tool. Select 'Use this client for an AI-powered agent' in Google Auth Platform. Keep Oreshnik's per-tool approval prompts enabled for send, reply, forward, trash, spam and other sensitive actions."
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
