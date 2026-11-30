package com.cndrih.oreshnik.ui

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan

/** Colours and sizes the renderer needs. The activity supplies them so the output follows the light/dark theme. */
class MarkdownTheme(
    val muted: Int,
    val codeBackground: Int,
    val quote: Int,
    val indentPx: Int
)

/**
 * Small dependency-free Markdown renderer for chat replies: headings, bold / italic / strikethrough, inline code,
 * links and bare URLs, bullet and numbered lists, block quotes and horizontal rules.
 *
 * Fenced code blocks are split out by the caller (MainActivity.addMessageContent). Pipe tables are turned into
 * a fenced "table" block by [tablesToFences] so they get the same horizontally scrollable monospace panel.
 */
object MarkdownRenderer {
    private const val FLAG = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE

    private val headingRe = Regex("^\\s{0,3}(#{1,6})\\s+(.*?)\\s*#*\\s*$")
    private val bulletRe = Regex("^(\\s*)[-*+]\\s+(.*)$")
    private val numberedRe = Regex("^(\\s*)(\\d{1,3})[.)]\\s+(.*)$")
    private val quoteRe = Regex("^\\s*>\\s?(.*)$")
    private val ruleRe = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")
    private val tableRowRe = Regex("^\\s*\\|.*\\|\\s*$")
    private val tableRuleRe = Regex("^\\s*\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?\\s*$")

    fun render(source: String, theme: MarkdownTheme): CharSequence {
        val out = SpannableStringBuilder()
        var blankPending = false
        for (raw in source.replace("\r\n", "\n").split('\n')) {
            val line = raw.trimEnd()
            if (line.isBlank()) {
                blankPending = out.isNotEmpty()
                continue
            }
            if (out.isNotEmpty()) out.append(if (blankPending) "\n\n" else "\n")
            blankPending = false
            val start = out.length
            val heading = headingRe.matchEntire(line)
            val bullet = bulletRe.matchEntire(line)
            val numbered = numberedRe.matchEntire(line)
            val quote = quoteRe.matchEntire(line)
            when {
                ruleRe.matches(line) -> {
                    out.append("────────────")
                    span(out, ForegroundColorSpan(theme.muted), start)
                }
                heading != null -> {
                    val level = heading.groupValues[1].length
                    appendInline(out, heading.groupValues[2], theme)
                    span(out, StyleSpan(Typeface.BOLD), start)
                    val size = when (level) {
                        1 -> 1.35f
                        2 -> 1.22f
                        3 -> 1.1f
                        else -> 1.0f
                    }
                    span(out, RelativeSizeSpan(size), start)
                }
                bullet != null -> {
                    out.append("•  ")
                    appendInline(out, bullet.groupValues[2], theme)
                    indent(out, start, bullet.groupValues[1].length / 2, theme)
                }
                numbered != null -> {
                    out.append(numbered.groupValues[2]).append(".  ")
                    appendInline(out, numbered.groupValues[3], theme)
                    indent(out, start, numbered.groupValues[1].length / 2, theme)
                }
                quote != null -> {
                    appendInline(out, quote.groupValues[1], theme)
                    span(out, ForegroundColorSpan(theme.muted), start)
                    span(out, QuoteSpan(theme.quote), start)
                }
                else -> appendInline(out, line, theme)
            }
        }
        return out
    }

    /** Rewrites GitHub-style pipe tables (outside fenced code) into ```table fences with aligned columns. */
    fun tablesToFences(content: String): String {
        if (!content.contains('|')) return content
        val lines = content.replace("\r\n", "\n").split('\n')
        val out = StringBuilder()
        var inFence = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                out.append(line).append('\n')
                i++
                continue
            }
            if (!inFence && tableRowRe.matches(line) && i + 1 < lines.size && tableRuleRe.matches(lines[i + 1])) {
                val rows = mutableListOf<List<String>>()
                var j = i
                while (j < lines.size && (j == i + 1 || tableRowRe.matches(lines[j]))) {
                    if (j != i + 1) rows.add(cells(lines[j]))
                    j++
                }
                out.append("```table\n").append(formatTable(rows)).append("```\n")
                i = j
                continue
            }
            out.append(line).append('\n')
            i++
        }
        return out.toString().trimEnd('\n')
    }

    private fun cells(line: String): List<String> =
        line.trim().trim('|').split('|').map { it.trim().replace("**", "").replace("`", "") }

    private fun formatTable(rows: List<List<String>>): String {
        if (rows.isEmpty()) return ""
        val columns = rows.maxOf { it.size }
        val widths = IntArray(columns) { c -> rows.maxOf { it.getOrElse(c) { "" }.length }.coerceIn(1, 48) }
        val text = StringBuilder()
        rows.forEachIndexed { r, row ->
            val padded = (0 until columns).map { c -> row.getOrElse(c) { "" }.take(48).padEnd(widths[c]) }
            text.append(padded.joinToString(" │ ").trimEnd()).append('\n')
            if (r == 0) text.append(widths.joinToString("─┼─") { "─".repeat(it) }).append('\n')
        }
        return text.toString()
    }

    private fun span(out: SpannableStringBuilder, what: Any, start: Int) {
        if (out.length > start) out.setSpan(what, start, out.length, FLAG)
    }

    private fun indent(out: SpannableStringBuilder, start: Int, depth: Int, theme: MarkdownTheme) {
        val first = depth * theme.indentPx
        span(out, LeadingMarginSpan.Standard(first, first + theme.indentPx), start)
    }

    private fun appendInline(out: SpannableStringBuilder, s: String, theme: MarkdownTheme) {
        val plain = StringBuilder()
        fun flush() {
            if (plain.isNotEmpty()) {
                out.append(plain)
                plain.setLength(0)
            }
        }
        val n = s.length
        var i = 0
        while (i < n) {
            val c = s[i]
            // Backslash escapes
            if (c == '\\' && i + 1 < n && "\\`*_{}[]()#+-.!|~>".indexOf(s[i + 1]) >= 0) {
                plain.append(s[i + 1])
                i += 2
                continue
            }
            // Inline code
            if (c == '`') {
                var ticks = 1
                while (i + ticks < n && s[i + ticks] == '`') ticks++
                val fence = "`".repeat(ticks)
                val close = s.indexOf(fence, i + ticks)
                if (close > i + ticks) {
                    flush()
                    val start = out.length
                    out.append(s.substring(i + ticks, close).trim())
                    span(out, TypefaceSpan("monospace"), start)
                    span(out, BackgroundColorSpan(theme.codeBackground), start)
                    span(out, RelativeSizeSpan(0.92f), start)
                    i = close + ticks
                } else {
                    plain.append(fence)
                    i += ticks
                }
                continue
            }
            val markerOk = c == '*' || i == 0 || !s[i - 1].isLetterOrDigit()
            // Bold (** or __) and strikethrough (~~)
            if ((c == '*' || c == '_' || c == '~') && i + 1 < n && s[i + 1] == c && markerOk) {
                val marker = "$c$c"
                val close = s.indexOf(marker, i + 2)
                if (close > i + 2 && !s[i + 2].isWhitespace()) {
                    flush()
                    val start = out.length
                    appendInline(out, s.substring(i + 2, close), theme)
                    span(out, if (c == '~') StrikethroughSpan() else StyleSpan(Typeface.BOLD), start)
                    i = close + 2
                    continue
                }
            }
            // Italic (* or _)
            if ((c == '*' || c == '_') && i + 1 < n && s[i + 1] != c && !s[i + 1].isWhitespace() && markerOk) {
                var close = s.indexOf(c, i + 1)
                while (close > 0 && (s[close - 1].isWhitespace() ||
                        (c == '_' && close + 1 < n && s[close + 1].isLetterOrDigit()))) {
                    close = s.indexOf(c, close + 1)
                }
                if (close > i + 1) {
                    flush()
                    val start = out.length
                    appendInline(out, s.substring(i + 1, close), theme)
                    span(out, StyleSpan(Typeface.ITALIC), start)
                    i = close + 1
                    continue
                }
            }
            // [label](https://url)
            if (c == '[') {
                val close = s.indexOf(']', i + 1)
                if (close > i && close + 1 < n && s[close + 1] == '(') {
                    val paren = s.indexOf(')', close + 2)
                    if (paren > close + 1) {
                        val url = s.substring(close + 2, paren).trim().substringBefore(' ')
                        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("mailto:")) {
                            flush()
                            val start = out.length
                            appendInline(out, s.substring(i + 1, close), theme)
                            span(out, URLSpan(url), start)
                            i = paren + 1
                            continue
                        }
                    }
                }
            }
            // Bare URLs
            if (c == 'h' && (s.startsWith("http://", i) || s.startsWith("https://", i)) &&
                (i == 0 || !s[i - 1].isLetterOrDigit())) {
                var end = i
                while (end < n && !s[end].isWhitespace() && "<>\"'".indexOf(s[end]) < 0) end++
                while (end > i && ".,;:!?)]}".indexOf(s[end - 1]) >= 0) end--
                if (end > i + 8) {
                    flush()
                    val start = out.length
                    val url = s.substring(i, end)
                    out.append(url)
                    span(out, URLSpan(url), start)
                    i = end
                    continue
                }
            }
            plain.append(c)
            i++
        }
        flush()
    }
}
