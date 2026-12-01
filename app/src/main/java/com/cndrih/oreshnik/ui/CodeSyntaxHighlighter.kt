package com.cndrih.oreshnik.ui

import android.text.Editable
import android.text.style.ForegroundColorSpan
import android.graphics.Color

/**
 * Lightweight, dependency-free syntax coloring for the Code editor.
 * Highlights structured diagnostic logs and common source/configuration formats.
 */
object CodeSyntaxHighlighter {
    private data class Palette(
        val keyword: Int,
        val string: Int,
        val comment: Int,
        val number: Int,
        val annotation: Int,
        val type: Int,
        val timestamp: Int,
        val info: Int,
        val warning: Int,
        val error: Int,
        val debug: Int,
        val tag: Int
    )

    private val light = Palette(
        keyword = Color.rgb(122, 63, 179),
        string = Color.rgb(35, 125, 76),
        comment = Color.rgb(117, 128, 143),
        number = Color.rgb(181, 83, 9),
        annotation = Color.rgb(3, 105, 161),
        type = Color.rgb(29, 101, 166),
        timestamp = Color.rgb(91, 111, 134),
        info = Color.rgb(31, 126, 67),
        warning = Color.rgb(173, 104, 0),
        error = Color.rgb(190, 45, 45),
        debug = Color.rgb(29, 101, 166),
        tag = Color.rgb(122, 63, 179)
    )

    private val dark = Palette(
        keyword = Color.rgb(199, 146, 234),
        string = Color.rgb(195, 232, 141),
        comment = Color.rgb(127, 132, 142),
        number = Color.rgb(247, 140, 108),
        annotation = Color.rgb(137, 221, 255),
        type = Color.rgb(130, 170, 255),
        timestamp = Color.rgb(137, 221, 255),
        info = Color.rgb(195, 232, 141),
        warning = Color.rgb(255, 203, 107),
        error = Color.rgb(255, 83, 112),
        debug = Color.rgb(130, 170, 255),
        tag = Color.rgb(199, 146, 234)
    )

    private val strings = Regex(
        "\"\"\"[\\s\\S]*?\"\"\"|'''[\\s\\S]*?'''|\\\"(?:\\\\.|[^\\\"\\\\])*\\\"|'(?:\\\\.|[^'\\\\])*'|`(?:\\\\.|[^`\\\\])*`"
    )
    private val comments = Regex("(?m)//[^\\n]*|/\\*[\\s\\S]*?\\*/|#[^\\n]*")
    private val keywords = Regex(
        "\\b(package|import|class|interface|object|enum|data|sealed|annotation|fun|val|var|const|let|function|def|return|if|else|when|switch|case|for|while|do|try|catch|finally|throw|throws|new|public|private|protected|internal|static|final|override|open|abstract|suspend|inline|companion|this|super|extends|implements|from|as|async|await|yield|break|continue|in|is|typeof|instanceof|export|default|struct|typedef|using|namespace|fn|pub|mut|match|use|where|select|insert|update|delete|create|alter|drop|join|on|group|by|order|limit|true|false|null|undefined|None|True|False|and|or|not|pass|lambda|with|class|self)\\b"
    )
    private val annotations = Regex("@[A-Za-z_][A-Za-z0-9_]*")
    private val numbers = Regex("\\b(?:0x[0-9A-Fa-f]+|0b[01]+|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)[fFdDlLuU]?\\b")
    private val types = Regex("\\b[A-Z][A-Za-z0-9_]*\\b")
    private val jsonKeys = Regex("\"(?:\\\\.|[^\"\\\\])*\"(?=\\s*:)")
    private val xmlTags = Regex("</?[A-Za-z][A-Za-z0-9_:.-]*")
    private val xmlAttributes = Regex("\\b[A-Za-z_:][A-Za-z0-9_:.-]*(?=\\s*=)")
    private val timestamps = Regex("(?m)^\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?")
    private val logLevels = Regex("\\[(INFO|SUCCESS|NOTICE|WARN|WARNING|ERROR|FATAL|DEBUG|TRACE|VERBOSE)\\]")
    private val logTags = Regex("\\[[A-Za-z][A-Za-z0-9_.-]*\\]")
    private val exceptionWords = Regex("\\b(?:Exception|IOException|IllegalArgumentException|SecurityException|Error|Caused by:)\\b")

    /**
     * Applies spans directly to the editor's Editable. The text itself is never replaced,
     * so the caret, selection, undo history and active IME composition remain undisturbed.
     */
    fun apply(editable: Editable, fileName: String, darkTheme: Boolean) {
        val text = editable.toString()
        editable.getSpans(0, editable.length, ForegroundColorSpan::class.java).forEach(editable::removeSpan)
        if (text.isEmpty() || text.length > 250_000) return

        val palette = if (darkTheme) dark else light
        val occupied = BooleanArray(text.length)

        fun paint(regex: Regex, color: Int, skipOccupied: Boolean = true) {
            regex.findAll(text).forEach { match ->
                val start = match.range.first
                val end = match.range.last + 1
                if (start < 0 || end > text.length || start >= end) return@forEach
                if (skipOccupied && (start until end).any { occupied[it] }) return@forEach
                editable.setSpan(ForegroundColorSpan(color), start, end, Editable.SPAN_EXCLUSIVE_EXCLUSIVE)
                for (index in start until end) occupied[index] = true
            }
        }

        val extension = fileName.substringAfterLast('.', "").lowercase()
        val isLog = extension in setOf("log", "txt") &&
            (text.contains("[INFO]") || text.contains("[ERROR]") || text.contains("[WARN]") ||
                timestamps.containsMatchIn(text))

        if (isLog) {
            paint(timestamps, palette.timestamp)
            paint(logTags, palette.tag)
            // Apply severity after generic bracket tags so severity retains its own semantic color.
            logLevels.findAll(text).forEach { match ->
                val color = when (match.groupValues[1].uppercase()) {
                    "INFO", "SUCCESS", "NOTICE" -> palette.info
                    "WARN", "WARNING" -> palette.warning
                    "ERROR", "FATAL" -> palette.error
                    else -> palette.debug
                }
                editable.setSpan(ForegroundColorSpan(color), match.range.first, match.range.last + 1,
                    Editable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            paint(exceptionWords, palette.error)
            paint(Regex("(?m)^\\s*at\\s+[^\\n]+"), palette.comment)
            return
        }

        if (extension == "json") paint(jsonKeys, palette.annotation)
        if (extension in setOf("xml", "html", "htm", "svg")) {
            paint(xmlTags, palette.type)
            paint(xmlAttributes, palette.annotation)
        }

        // Strings and comments are colored first and protected from keyword/number matches.
        paint(strings, palette.string)
        paint(comments, palette.comment)
        paint(annotations, palette.annotation)
        paint(keywords, palette.keyword)
        paint(numbers, palette.number)
        paint(types, palette.type)
    }
}
