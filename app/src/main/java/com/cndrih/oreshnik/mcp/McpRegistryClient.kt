package com.cndrih.oreshnik.mcp

import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Public discovery client for the official MCP Registry.
 *
 * The Android client only advertises servers that publish a usable HTTPS Streamable HTTP
 * remote. Local stdio packages and unresolved URL templates are intentionally excluded.
 */
data class McpRegistryEntry(
    val serverName: String,
    val title: String,
    val description: String,
    val version: String,
    val endpoint: String,
    val websiteUrl: String? = null,
    val repositoryUrl: String? = null,
    val iconUrl: String? = null,
    val category: String = "Other",
    val publishedAt: String? = null,
    val interactive: Boolean = false
) {
    val publisher: String get() = serverName.substringBefore('/').ifBlank { "MCP publisher" }
    val profileId: String get() {
        val digest = MessageDigest.getInstance("SHA-256").digest(serverName.toByteArray(Charsets.UTF_8))
        return "registry-" + digest.take(12).joinToString("") { "%02x".format(it) }
    }

    fun toProfile(): McpServerProfile = McpServerProfile(
        id = profileId,
        name = title,
        endpoint = endpoint,
        transport = "streamable_http",
        enabled = false,
        requiresApproval = true
    )

    fun toJson(): JSONObject = JSONObject()
        .put("serverName", serverName)
        .put("title", title)
        .put("description", description)
        .put("version", version)
        .put("endpoint", endpoint)
        .put("websiteUrl", websiteUrl ?: JSONObject.NULL)
        .put("repositoryUrl", repositoryUrl ?: JSONObject.NULL)
        .put("iconUrl", iconUrl ?: JSONObject.NULL)
        .put("category", category)
        .put("publishedAt", publishedAt ?: JSONObject.NULL)
        .put("interactive", interactive)

    companion object {
        fun fromJson(value: JSONObject): McpRegistryEntry = McpRegistryEntry(
            serverName = value.optString("serverName"),
            title = value.optString("title"),
            description = value.optString("description"),
            version = value.optString("version"),
            endpoint = value.optString("endpoint"),
            websiteUrl = value.optNullableString("websiteUrl"),
            repositoryUrl = value.optNullableString("repositoryUrl"),
            iconUrl = value.optNullableString("iconUrl"),
            category = value.optString("category", "Other"),
            publishedAt = value.optNullableString("publishedAt"),
            interactive = value.optBoolean("interactive", false)
        )

        private fun JSONObject.optNullableString(key: String): String? =
            optString(key).takeIf { it.isNotBlank() && it != "null" }
    }
}

data class McpRegistryPage(
    val entries: List<McpRegistryEntry>,
    val nextCursor: String?,
    val pageCount: Int
)

class McpRegistryClient(
    private val baseUrl: String = "https://registry.modelcontextprotocol.io",
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()
) {
    fun list(
        cursor: String? = null,
        search: String? = null,
        limit: Int = PAGE_SIZE
    ): McpRegistryPage {
        val query = mutableListOf("limit=${limit.coerceIn(10, 100)}", "version=latest")
        val normalizedSearch = search?.trim().orEmpty()
        // The official registry rejects names shorter than three characters.
        if (normalizedSearch.length >= 3) query += "search=${encode(normalizedSearch)}"
        if (!cursor.isNullOrBlank()) query += "cursor=${encode(cursor)}"
        val url = "${baseUrl.trimEnd('/')}/v0.1/servers?${query.joinToString("&")}"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "Oreshnik-Android-MCP-Marketplace")
            .get()
            .build()

        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            require(body.toByteArray(Charsets.UTF_8).size <= MAX_RESPONSE_BYTES) {
                "The MCP Registry response exceeded the safety limit."
            }
            if (!response.isSuccessful) {
                val detail = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty()
                throw IllegalStateException(
                    "MCP Registry returned HTTP ${response.code}" +
                        if (detail.isNotBlank()) ": ${detail.take(180)}" else "."
                )
            }
            val payload = JSONObject(body)
            val records = payload.optJSONArray("servers") ?: JSONArray()
            val entries = LinkedHashMap<String, McpRegistryEntry>()
            for (index in 0 until records.length()) {
                val wrapper = records.optJSONObject(index) ?: continue
                val server = wrapper.optJSONObject("server") ?: continue
                val registryStatus = wrapper.optJSONObject("_meta")
                    ?.optJSONObject(OFFICIAL_META_KEY)
                val status = registryStatus?.optString("status").orEmpty()
                if (status.isNotBlank() && status != "active") continue
                if (registryStatus?.has("isLatest") == true && !registryStatus.optBoolean("isLatest")) continue

                val serverName = server.optString("name").trim()
                if (serverName.isBlank()) continue
                val description = server.optString("description").trim()
                if (description.isBlank()) continue
                val title = server.optString("title").trim().ifBlank {
                    serverName.substringAfter('/').replace('-', ' ').replace('_', ' ')
                        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                }
                val remotes = server.optJSONArray("remotes") ?: continue
                val endpoint = findStreamableEndpoint(remotes) ?: continue
                val website = server.optString("websiteUrl").takeIf(::isSafeHttpsUrl)
                val repository = server.optJSONObject("repository")
                    ?.optString("url").orEmpty().takeIf(::isSafeHttpsUrl)
                val icon = safeIcon(server.optJSONArray("icons"))
                val publisherMetadata = server.optJSONObject("_meta") ?: JSONObject()
                val category = categoryFromMetadata(publisherMetadata)
                    ?: inferCategory("$serverName $title $description")
                val interactive = metadataDeclaresInteractive(publisherMetadata)
                val publishedAt = registryStatus?.optString("publishedAt")
                    ?.takeIf { it.isNotBlank() && it != "null" }

                entries[serverName] = McpRegistryEntry(
                    serverName = serverName,
                    title = title.take(100),
                    description = description.take(500),
                    version = server.optString("version"),
                    endpoint = endpoint,
                    websiteUrl = website,
                    repositoryUrl = repository,
                    iconUrl = icon,
                    category = category,
                    publishedAt = publishedAt,
                    interactive = interactive
                )
            }

            val metadata = payload.optJSONObject("metadata")
            val next = metadata?.optString("nextCursor")
                ?.takeIf { it.isNotBlank() && it != "null" }
            return McpRegistryPage(
                entries = entries.values.toList(),
                nextCursor = next,
                pageCount = records.length()
            )
        }
    }

    private fun findStreamableEndpoint(remotes: JSONArray): String? {
        for (index in 0 until remotes.length()) {
            val remote = remotes.optJSONObject(index) ?: continue
            if (!remote.optString("type").equals("streamable-http", ignoreCase = true)) continue
            val url = remote.optString("url").trim()
            if (url.contains('{') || url.contains('}') || !isSafeHttpsUrl(url)) continue
            return url
        }
        return null
    }

    private fun safeIcon(icons: JSONArray?): String? {
        if (icons == null) return null
        for (index in 0 until icons.length()) {
            val icon = icons.optJSONObject(index) ?: continue
            val src = icon.optString("src").trim()
            if (!isSafeHttpsUrl(src)) continue
            val mime = icon.optString("mimeType").lowercase()
            // Avoid inline SVG/script-capable formats in marketplace list cells.
            if (mime.isBlank() || mime in setOf("image/png", "image/jpeg", "image/jpg", "image/webp")) return src
        }
        return null
    }

    private fun categoryFromMetadata(metadata: JSONObject): String? {
        val candidates = mutableListOf<String>()
        fun visit(value: Any?, depth: Int) {
            if (depth > 4) return
            when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val child = value.opt(key)
                        if (key.equals("category", true) || key.equals("categories", true)) {
                            when (child) {
                                is String -> candidates += child
                                is JSONArray -> for (i in 0 until child.length()) child.optString(i).takeIf { it.isNotBlank() }?.let(candidates::add)
                            }
                        } else if (child is JSONObject) visit(child, depth + 1)
                    }
                }
                is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), depth + 1)
            }
        }
        visit(metadata, 0)
        return candidates.firstNotNullOfOrNull(::canonicalCategory)
    }

    private fun metadataDeclaresInteractive(metadata: JSONObject): Boolean {
        var declared = false
        fun visit(value: Any?, depth: Int) {
            if (depth > 4 || declared) return
            when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val child = value.opt(key)
                        if (key.equals("interactive", true) && child == true) declared = true
                        else if (child is JSONObject || child is JSONArray) visit(child, depth + 1)
                    }
                }
                is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), depth + 1)
            }
        }
        visit(metadata, 0)
        return declared
    }

    private fun canonicalCategory(value: String): String? {
        val normalized = value.lowercase().replace('_', ' ').replace('-', ' ').trim()
        return when {
            normalized.contains("commerce") || normalized.contains("shopping") || normalized.contains("ecommerce") -> "Commerce & shopping"
            normalized.contains("communication") || normalized.contains("messaging") || normalized.contains("email") -> "Communication"
            normalized.contains("consumer health") || normalized.contains("fitness") -> "Consumer health"
            normalized.contains("creative") || normalized.contains("design") -> "Creative"
            normalized.contains("data") || normalized.contains("analytics") || normalized.contains("database") -> "Data & analytics"
            normalized.contains("developer") || normalized.contains("software development") || normalized.contains("coding") -> "Developer tools"
            normalized.contains("education") || normalized.contains("learning") -> "Education"
            normalized.contains("financial") || normalized.contains("finance") || normalized.contains("banking") -> "Financial services"
            normalized.contains("life science") || normalized.contains("biomedical") || normalized.contains("pharma") -> "Health & life sciences"
            normalized.contains("health") || normalized.contains("medical") -> "Consumer health"
            normalized.contains("legal") -> "Legal"
            normalized.contains("media") || normalized.contains("entertainment") || normalized.contains("video") || normalized.contains("audio") -> "Media & entertainment"
            normalized.contains("nonprofit") || normalized.contains("non profit") || normalized.contains("charity") -> "Nonprofit"
            normalized.contains("sales") || normalized.contains("marketing") || normalized.contains("crm") -> "Sales & marketing"
            normalized.contains("travel") || normalized.contains("tourism") || normalized.contains("hotel") -> "Travel"
            normalized.contains("productivity") || normalized.contains("project management") -> "Productivity"
            normalized == "other" -> "Other"
            else -> null
        }
    }

    private fun inferCategory(value: String): String {
        val text = value.lowercase()
        val guesses = listOf(
            "financial" to listOf("bank", "finance", "accounting", "invoice", "payment", "ledger"),
            "commerce" to listOf("shop", "commerce", "store", "ecommerce", "catalog", "order"),
            "communication" to listOf("email", "mail", "calendar", "slack", "chat", "message", "meeting"),
            "health" to listOf("health", "fitness", "medical", "doctor", "patient", "clinical"),
            "creative" to listOf("design", "figma", "canva", "image", "creative", "illustration"),
            "data" to listOf("database", "analytics", "sql", "warehouse", "query", "data"),
            "developer" to listOf("github", "gitlab", "code", "developer", "repository", "build", "debug", "api"),
            "education" to listOf("education", "course", "learning", "school", "student"),
            "legal" to listOf("legal", "law", "court", "contract"),
            "media" to listOf("media", "video", "audio", "podcast", "spotify", "youtube"),
            "nonprofit" to listOf("nonprofit", "charity", "donation", "volunteer"),
            "sales" to listOf("sales", "marketing", "crm", "campaign", "lead"),
            "travel" to listOf("travel", "flight", "hotel", "booking", "maps", "trip"),
            "productivity" to listOf("task", "project", "notion", "document", "workspace", "todo")
        )
        val hit = guesses.firstOrNull { (_, words) -> words.any { text.contains(it) } }?.first
        return when (hit) {
            "financial" -> "Financial services"
            "commerce" -> "Commerce & shopping"
            "communication" -> "Communication"
            "health" -> "Consumer health"
            "creative" -> "Creative"
            "data" -> "Data & analytics"
            "developer" -> "Developer tools"
            "education" -> "Education"
            "legal" -> "Legal"
            "media" -> "Media & entertainment"
            "nonprofit" -> "Nonprofit"
            "sales" -> "Sales & marketing"
            "travel" -> "Travel"
            "productivity" -> "Productivity"
            else -> "Other"
        }
    }

    private fun isSafeHttpsUrl(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && uri.fragment == null && !value.contains('{') && !value.contains('}')
    }.getOrDefault(false)

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val PAGE_SIZE = 100
        private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
        private const val OFFICIAL_META_KEY = "io.modelcontextprotocol.registry/official"
    }
}
