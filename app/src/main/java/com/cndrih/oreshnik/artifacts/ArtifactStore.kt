package com.cndrih.oreshnik.artifacts

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.UUID

const val KIND_DESIGN = "design"
const val KIND_DOCS = "docs"
const val KIND_SLIDES = "slides"
const val KIND_PROJECT = "project"
const val KIND_OTHER = "other"

data class Artifact(
    val id: String,
    val title: String,
    val kind: String,
    val language: String,
    val content: String,
    val sourceKey: String,
    val sessionId: String?,
    val projectId: String?,
    val pinned: Boolean,
    val createdAt: Long,
    val updatedAt: Long
) {
    /** Incognito artifacts are shown but never written to disk. */
    val transient: Boolean get() = id.startsWith("tmp-")
    val isWeb: Boolean get() = language == "html" || language == "svg"
    /** Only pages, documents and slides get a card inside the chat; long code stays an ordinary code block. */
    val showsCard: Boolean get() = kind != KIND_OTHER
    val extension: String
        get() = when (language) {
            "html" -> "html"; "svg" -> "svg"; "markdown" -> "md"
            "kotlin" -> "kt"; "python" -> "py"; "javascript" -> "js"; "typescript" -> "ts"
            "bash", "shell", "sh" -> "sh"; "json" -> "json"; "css" -> "css"; "java" -> "java"
            "c" -> "c"; "cpp", "c++" -> "cpp"; "go" -> "go"; "rust" -> "rs"; "php" -> "php"
            "yaml", "yml" -> "yml"; "xml" -> "xml"; "sql" -> "sql"
            else -> "txt"
        }
}

/**
 * Artifacts are pages, documents, slide decks and long code files that the assistant produced inside a chat.
 * They are detected from fenced code blocks in assistant replies, stored one JSON file each (filesDir/artifacts)
 * and listed in the Artifacts tab. Deleting one remembers its source key so it is not re-created on the next scan.
 */
class ArtifactStore(context: Context) {
    private val dir = File(context.filesDir, "artifacts").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("artifacts_v1", Context.MODE_PRIVATE)
    private var cache: MutableList<Artifact>? = null

    @Synchronized
    private fun all(): MutableList<Artifact> {
        cache?.let { return it }
        val loaded = (dir.listFiles { f -> f.extension == "json" } ?: emptyArray()).mapNotNull { f ->
            runCatching { parse(JSONObject(f.readText())) }.getOrNull()
        }.sortedByDescending { it.updatedAt }.toMutableList()
        cache = loaded
        return loaded
    }

    @Synchronized fun list(): List<Artifact> = all().toList()
    @Synchronized fun get(id: String?): Artifact? = if (id == null) null else all().firstOrNull { it.id == id }
    @Synchronized fun forSession(sessionId: String?): List<Artifact> =
        if (sessionId == null) emptyList() else all().filter { it.sessionId == sessionId }

    /**
     * Returns the artifact for a code block, creating it the first time. Null when the block is not artifact-worthy
     * or the user deleted it earlier. With [persist] = false (incognito) a throw-away artifact is returned.
     */
    @Synchronized
    fun resolve(
        sourceKey: String, rawLanguage: String, source: String, sessionId: String?, projectId: String?,
        persist: Boolean, createdAt: Long = System.currentTimeMillis()
    ): Artifact? {
        val candidate = classify(rawLanguage, source) ?: return null
        if (persist) {
            if (sourceKey in dismissed()) return null
            all().firstOrNull { it.sourceKey == sourceKey }?.let { return it }
        }
        val artifact = Artifact(
            id = (if (persist) "" else "tmp-") + UUID.randomUUID().toString(),
            title = candidate.title, kind = candidate.kind, language = candidate.language, content = source.take(MAX_CHARS),
            sourceKey = sourceKey, sessionId = sessionId, projectId = projectId, pinned = false,
            createdAt = createdAt, updatedAt = createdAt
        )
        if (persist) {
            save(artifact)
            all().add(0, artifact)
            all().sortByDescending { it.updatedAt }
        }
        return artifact
    }

    /**
     * Persist a successful AI-created/built project independently of code-fence artifact detection.
     * sourceKey is stable for a project in a chat, so later successful writes/builds update one record.
     */
    @Synchronized
    fun recordProject(
        title: String,
        metadata: String,
        sourceKey: String,
        sessionId: String?,
        projectId: String?,
        createdAt: Long = System.currentTimeMillis()
    ): Artifact? {
        if (sourceKey in dismissed()) return null
        val existing = all().firstOrNull { it.sourceKey == sourceKey }
        if (existing != null) {
            val updated = existing.copy(
                title = title.take(100).ifBlank { existing.title },
                kind = KIND_PROJECT,
                language = "json",
                content = metadata.take(MAX_CHARS),
                sessionId = sessionId ?: existing.sessionId,
                projectId = projectId ?: existing.projectId,
                updatedAt = System.currentTimeMillis()
            )
            val index = all().indexOfFirst { it.id == existing.id }
            if (index >= 0) all()[index] = updated
            save(updated)
            all().sortByDescending { it.updatedAt }
            return updated
        }
        val artifact = Artifact(
            id = UUID.randomUUID().toString(),
            title = title.take(100).ifBlank { "Android project" },
            kind = KIND_PROJECT,
            language = "json",
            content = metadata.take(MAX_CHARS),
            sourceKey = sourceKey,
            sessionId = sessionId,
            projectId = projectId,
            pinned = false,
            createdAt = createdAt,
            updatedAt = System.currentTimeMillis()
        )
        save(artifact)
        all().add(0, artifact)
        all().sortByDescending { it.updatedAt }
        return artifact
    }

    @Synchronized
    fun update(id: String, change: (Artifact) -> Artifact): Artifact? {
        val list = all()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = change(list[index]).copy(updatedAt = System.currentTimeMillis())
        list[index] = updated
        list.sortByDescending { it.updatedAt }
        save(updated)
        return updated
    }

    /** Pinning must not change the "Edited" time. */
    @Synchronized
    fun setPinned(id: String, pinned: Boolean) {
        val list = all()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return
        list[index] = list[index].copy(pinned = pinned)
        save(list[index])
    }

    @Synchronized
    fun delete(id: String) {
        val list = all()
        val artifact = list.firstOrNull { it.id == id } ?: return
        list.remove(artifact)
        File(dir, "$id.json").delete()
        prefs.edit().putStringSet(KEY_DISMISSED, dismissed() + artifact.sourceKey).apply()
    }

    private fun dismissed(): Set<String> = prefs.getStringSet(KEY_DISMISSED, emptySet()).orEmpty()

    private fun save(a: Artifact) {
        val json = JSONObject().put("id", a.id).put("title", a.title).put("kind", a.kind).put("language", a.language)
            .put("content", a.content).put("sourceKey", a.sourceKey).put("sessionId", a.sessionId ?: JSONObject.NULL)
            .put("projectId", a.projectId ?: JSONObject.NULL).put("pinned", a.pinned)
            .put("createdAt", a.createdAt).put("updatedAt", a.updatedAt)
        File(dir, "${a.id}.json").writeText(json.toString())
    }

    private fun parse(o: JSONObject) = Artifact(
        id = o.getString("id"), title = o.optString("title"), kind = o.optString("kind", KIND_OTHER),
        language = o.optString("language"), content = o.optString("content"), sourceKey = o.optString("sourceKey"),
        sessionId = if (o.isNull("sessionId")) null else o.optString("sessionId"),
        projectId = if (o.isNull("projectId")) null else o.optString("projectId"),
        pinned = o.optBoolean("pinned"), createdAt = o.optLong("createdAt"), updatedAt = o.optLong("updatedAt")
    )

    class Candidate(val title: String, val kind: String, val language: String)

    companion object {
        private const val KEY_DISMISSED = "dismissed"
        const val MAX_CHARS = 400_000
        private val FENCE = Regex("""(?s)```([A-Za-z0-9_+.-]*)[ \t]*\n(.*?)```""")
        private val NOT_ARTIFACTS = setOf("", "table", "text", "txt", "output", "console", "log", "plaintext")

        /** (language, source) of every fenced block, using exactly the same rule the chat renderer uses. */
        fun extractBlocks(content: String): List<Pair<String, String>> =
            FENCE.findAll(content).map { it.groupValues[1] to it.groupValues[2].trimEnd() }.toList()

        fun normalizeLanguage(raw: String): String = when (val l = raw.trim().lowercase()) {
            "htm" -> "html"; "md", "doc", "docs", "document" -> "markdown"; "kt" -> "kotlin"; "py" -> "python"
            "js" -> "javascript"; "ts" -> "typescript"; else -> l
        }

        fun classify(rawLanguage: String, source: String): Candidate? {
            val lang = normalizeLanguage(rawLanguage)
            return when {
                lang == "html" ->
                    if (source.length < 80 || !source.contains('<')) null
                    else Candidate(htmlTitle(source), if (looksLikeSlides(source)) KIND_SLIDES else KIND_DESIGN, lang)
                lang == "svg" ->
                    if (source.length < 60 || !source.contains("<svg", ignoreCase = true)) null
                    else Candidate(svgTitle(source), KIND_DESIGN, lang)
                lang == "markdown" ->
                    if (source.length < 300) null else Candidate(markdownTitle(source), KIND_DOCS, lang)
                lang in NOT_ARTIFACTS -> null
                source.lineSequence().count() >= 40 -> Candidate(codeTitle(lang, source), KIND_OTHER, lang)
                else -> null
            }
        }

        private fun clean(text: String): String =
            text.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace(Regex("\\s+"), " ").trim().take(60)

        private fun htmlTitle(source: String): String {
            Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(source)
                ?.groupValues?.get(1)?.let { clean(it) }?.takeIf { it.isNotBlank() }?.let { return it }
            Regex("<h1[^>]*>(.*?)</h1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(source)
                ?.groupValues?.get(1)?.let { clean(it) }?.takeIf { it.isNotBlank() }?.let { return it }
            return "Untitled page"
        }

        private fun svgTitle(source: String): String =
            Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(source)
                ?.groupValues?.get(1)?.let { clean(it) }?.takeIf { it.isNotBlank() } ?: "Illustration"

        private fun looksLikeSlides(source: String): Boolean {
            val slideClass = Regex("""class\s*=\s*["'][^"']*\bslide\b""", RegexOption.IGNORE_CASE).findAll(source).count()
            val sections = Regex("<section", RegexOption.IGNORE_CASE).findAll(source).count()
            return slideClass >= 3 || (sections >= 4 && source.contains("slide", ignoreCase = true))
        }

        private fun markdownTitle(source: String): String {
            val heading = source.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("#") }
            val line = heading?.trimStart('#', ' ') ?: source.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
            return clean(line).ifBlank { "Untitled document" }
        }

        private fun codeTitle(lang: String, source: String): String {
            val first = source.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty().take(50)
            return if (first.isBlank()) "${lang.replaceFirstChar { it.uppercase() }} code" else first
        }
    }
}
