package com.cndrih.oreshnik.tools

internal data class NormalizedBrowserSearchQuery(
    val query: String,
    val sourceArgument: String
)

/**
 * Normalize the common argument aliases emitted by different function-calling models.
 * exact_phrase is a last-resort query only when the model omitted query altogether; the
 * normal web-search case continues to treat it as a filter.
 */
internal fun normalizeBrowserSearchQuery(args: Map<String, String>): NormalizedBrowserSearchQuery {
    val candidates = listOf(
        "query" to args["query"],
        "search_query" to args["search_query"],
        "q" to args["q"],
        "text" to args["text"],
        "value" to args["value"],
        "exact_phrase" to args["exact_phrase"]
    )
    val (source, value) = candidates.firstOrNull { !it.second.isNullOrBlank() }
        ?: return NormalizedBrowserSearchQuery("", "")
    return NormalizedBrowserSearchQuery(value!!.trim().take(800), source)
}
