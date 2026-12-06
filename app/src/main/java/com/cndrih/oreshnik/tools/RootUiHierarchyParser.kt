package com.cndrih.oreshnik.tools

/**
 * Bounded parser for uiautomator's compact one-line XML. The full XML is inspected before
 * producing any output cap, so a matching node near the end of the hierarchy is not lost.
 */
internal object RootUiHierarchyParser {
    private val nodeTag = Regex("""<node\b[^>]*?/?>""")
    private val attribute = Regex("([A-Za-z_:][A-Za-z0-9_.:-]*)\\s*=\\s*\"([^\"]*)\"")

    fun findNode(xml: String, selector: String): String? {
        val query = selector.trim()
        if (query.isEmpty()) return null
        return nodeTag.findAll(xml).mapNotNull { match ->
            val values = attributes(match.value)
            val searchable = listOf("text", "content-desc", "resource-id")
                .map { values[it].orEmpty() }
            if (searchable.none { it.contains(query, ignoreCase = true) }) return@mapNotNull null
            describe(values)
        }.firstOrNull()
    }

    fun summarize(xml: String, maxChars: Int = 24_000): String {
        val output = StringBuilder()
        var count = 0
        nodeTag.findAll(xml).forEach { match ->
            if (output.length >= maxChars) return@forEach
            val line = describe(attributes(match.value))
            if (line.isNotBlank()) {
                if (output.isNotEmpty()) output.append('\n')
                output.append(line)
                count++
            }
        }
        if (output.length > maxChars) output.setLength(maxChars)
        if (nodeTag.containsMatchIn(xml) && nodeTag.findAll(xml).count() > count) {
            output.append("\n[UI hierarchy summary truncated at $maxChars characters.]")
        }
        return "uiautomator hierarchy summary ($count nodes):\n$output"
    }

    private fun attributes(tag: String): Map<String, String> =
        attribute.findAll(tag).associate { it.groupValues[1] to decodeXml(it.groupValues[2]) }

    private fun decodeXml(value: String): String = value
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    private fun describe(values: Map<String, String>): String {
        val passwordField = values["password"].equals("true", ignoreCase = true) ||
            values["content-desc"].orEmpty().contains(Regex("(?i)password|passcode|one[- ]time code|otp"))
        fun item(key: String, label: String): String {
            val raw = values[key].orEmpty()
            val safe = if (passwordField && key in setOf("text", "content-desc")) {
                "[REDACTED_SENSITIVE_FIELD]"
            } else raw
            return safe.takeIf { it.isNotBlank() }?.let { "$label=$it" }.orEmpty()
        }
        return listOf(
            item("text", "text"),
            item("content-desc", "contentDescription"),
            item("resource-id", "viewId"),
            item("class", "class"),
            item("bounds", "bounds"),
            item("clickable", "clickable"),
            item("scrollable", "scrollable"),
            item("focused", "focused")
        ).filter { it.isNotBlank() }.joinToString(" · ")
    }
}
