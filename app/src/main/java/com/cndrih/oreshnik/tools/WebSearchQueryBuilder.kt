package com.cndrih.oreshnik.tools

import java.net.URLEncoder

/**
 * Builds search-engine queries without executing operators locally. Only documented public
 * search operators are accepted from the optional operators field.
 */
internal object WebSearchQueryBuilder {
    val supportedEngines = setOf("google", "bing", "duckduckgo")

    private val domainPattern = Regex("^(?:\\\\*\\\\.)?[A-Za-z0-9.-]{1,253}$")
    private val extensionPattern = Regex("^[A-Za-z0-9]{2,8}$")
    private val datePattern = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val operatorPattern = Regex(
        """(?i)(site|filetype|ext|intitle|allintitle|inurl|allinurl|intext|inanchor|after|before|related):(?:"([^"]+)"|'([^']+)'|([^\s]+))"""
    )
    private val inlineSearchOperatorPattern = Regex(
        """(?i)(?:^|\s)(site|filetype|ext|intitle|allintitle|inurl|allinurl|intext|inanchor|after|before|related|cache|info):"""
    )

    /** True when the raw search text already contains Google-style operators. */
    fun containsPublicSearchOperators(query: String): Boolean =
        inlineSearchOperatorPattern.containsMatchIn(query)

    /**
     * Wikipedia's plain-text search cannot honour Google dorks or structured search filters.
     * Only use it for an unconstrained natural-language query.
     */
    fun allowsWikipediaFallback(
        query: String,
        site: String = "",
        fileType: String = "",
        exactPhrase: String = "",
        excludeTerms: List<String> = emptyList(),
        after: String = "",
        before: String = "",
        operators: String = ""
    ): Boolean =
        !containsPublicSearchOperators(query) &&
            site.isBlank() && fileType.isBlank() && exactPhrase.isBlank() &&
            excludeTerms.isEmpty() && after.isBlank() && before.isBlank() && operators.isBlank()

    fun buildQuery(
        query: String,
        site: String = "",
        fileType: String = "",
        exactPhrase: String = "",
        excludeTerms: List<String> = emptyList(),
        after: String = "",
        before: String = "",
        operators: String = ""
    ): String {
        val base = query.trim().take(800)
        if (base.isBlank()) return ""
        val parts = mutableListOf(base)

        val phrase = exactPhrase.trim().replace("\"", "").take(180)
        if (phrase.isNotBlank() && !base.contains(phrase, ignoreCase = true)) {
            parts += "\"$phrase\""
        }

        val cleanSite = site.trim().removePrefix("https://").removePrefix("http://").substringBefore('/')
        if (cleanSite.isNotBlank() && domainPattern.matches(cleanSite)) parts += "site:$cleanSite"

        val cleanType = fileType.trim().removePrefix(".")
        if (cleanType.isNotBlank() && extensionPattern.matches(cleanType)) parts += "filetype:$cleanType"

        if (after.matches(datePattern)) parts += "after:$after"
        if (before.matches(datePattern)) parts += "before:$before"

        excludeTerms.asSequence()
            .flatMap { it.split(Regex("\\s+")) }
            .map { it.trim().trim('"', '\'') }
            .filter { it.matches(Regex("^[A-Za-z0-9_.-]{1,48}$")) }
            .distinct()
            .take(8)
            .forEach { parts += "-$it" }

        parts += safeOperatorClauses(operators)
        return parts.distinct().joinToString(" ").replace(Regex("\\s+"), " ").take(1200)
    }

    fun buildVariants(
        query: String,
        mode: String = "advanced",
        site: String = "",
        fileType: String = "",
        exactPhrase: String = "",
        excludeTerms: List<String> = emptyList(),
        after: String = "",
        before: String = "",
        operators: String = ""
    ): List<String> {
        val primary = buildQuery(query, site, fileType, exactPhrase, excludeTerms, after, before, operators)
        if (primary.isBlank()) return emptyList()
        val variants = linkedSetOf(primary)
        val normalizedMode = mode.lowercase().trim()

        // Quoting an entire dork expression turns operators such as site: and filetype:
        // into literal search terms. Preserve raw operator queries instead of generating an
        // exact-phrase variant that silently disables their search semantics.
        val hasInlineDorks = containsPublicSearchOperators(query)
        if ((normalizedMode == "advanced" || normalizedMode == "deep") && !hasInlineDorks) {
            val broad = buildQuery(query, site, fileType, "", excludeTerms, after, before, operators)
            if (broad.isNotBlank()) variants += broad
            if (exactPhrase.isBlank() && query.trim().split(Regex("\\s+")).size > 1) {
                val phrase = query.trim().replace("\"", "")
                val exact = buildQuery("\"$phrase\"", site, fileType, "", excludeTerms, after, before, operators)
                if (exact.isNotBlank()) variants += exact
            }
        }
        if (normalizedMode == "deep" && !hasInlineDorks) {
            val titleTerms = query.trim().split(Regex("\\s+")).take(3).joinToString(" ")
            if (titleTerms.length >= 3) {
                val titleOperator = "intitle:\"$titleTerms\""
                val titleQuery = buildQuery(query, site, fileType, exactPhrase, excludeTerms, after, before,
                    listOf(operators, titleOperator).filter { it.isNotBlank() }.joinToString(" "))
                if (titleQuery.isNotBlank()) variants += titleQuery
            }
        }
        return variants.take(3)
    }

    fun searchUrl(engine: String, query: String): String {
        val base = when (engine.lowercase()) {
            "bing" -> "https://www.bing.com/search?q="
            "duckduckgo", "ddg" -> "https://html.duckduckgo.com/html/?q="
            else -> "https://www.google.com/search?q="
        }
        return base + URLEncoder.encode(query, "UTF-8")
    }

    private fun safeOperatorClauses(raw: String): List<String> =
        operatorPattern.findAll(raw.take(800)).mapNotNull { match ->
            val operator = match.groupValues[1].lowercase()
            val value = listOf(match.groupValues[2], match.groupValues[3], match.groupValues[4])
                .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (value.isBlank() || value.length > 180 || value.contains("://")) return@mapNotNull null
            when (operator) {
                "site" -> value.takeIf { domainPattern.matches(it.substringBefore('/')) }?.let { "site:$it" }
                "filetype", "ext" -> value.removePrefix(".").takeIf { extensionPattern.matches(it) }?.let { "filetype:$it" }
                "after", "before" -> value.takeIf { it.matches(datePattern) }?.let { "$operator:$it" }
                "intitle", "allintitle", "inurl", "allinurl", "intext", "inanchor", "related" ->
                    value.takeIf { it.matches(Regex("^[A-Za-z0-9_./*+ -]{1,120}$")) }?.let {
                        val rendered = if (it.any(Char::isWhitespace)) "\"$it\"" else it
                        "$operator:$rendered"
                    }
                else -> null
            }
        }.distinct().take(8).toList()
}
