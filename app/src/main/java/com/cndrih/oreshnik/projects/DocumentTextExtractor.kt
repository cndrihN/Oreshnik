package com.cndrih.oreshnik.projects

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Xml
import com.cndrih.oreshnik.AppFileLogger
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.math.sqrt

/**
 * Converts common office documents and source archives into bounded text for AI chat/project context.
 *
 * Supported: PDF (including scanned/image-only pages through on-device OCR), DOCX, XLSX, PPTX, ODT, ODS,
 * ODP, EPUB, RTF, ZIP/JAR/APK/AAB/AAR and text/code files.
 * Encrypted office files and legacy binary DOC/XLS/PPT files need a dedicated converter.
 * ZIP members are inspected in memory only; archive paths are never extracted to disk.
 */
object DocumentTextExtractor {
    private const val MAX_BINARY_BYTES = 20 * 1024 * 1024
    private const val MAX_ARCHIVE_EXPANDED_BYTES = 60L * 1024L * 1024L
    private const val MAX_ARCHIVE_ENTRIES = 2_000
    private const val MAX_XML_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_OUTPUT_CHARS = 60_000
    private const val MAX_ARCHIVE_PREVIEW_CHARS = 1_000_000

    // OCR is performed locally using the bundled ML Kit Latin recognizer.
    // These bounds limit memory usage and the amount of work per uploaded document.
    private const val MAX_PDF_PAGES_TO_INSPECT = 300
    private const val MAX_OCR_PAGES_PER_PDF = 25
    private const val MIN_NATIVE_PAGE_TEXT_CHARS = 36
    private const val OCR_MAX_BITMAP_PIXELS = 4_000_000.0
    private const val OCR_MAX_RENDER_SCALE = 2.0f
    private const val OCR_MIN_RENDER_SCALE = 0.5f
    private const val OCR_TIMEOUT_SECONDS = 45L

    private val textExtensions = setOf(
        "txt", "md", "markdown", "rst", "adoc", "csv", "tsv", "json", "jsonl", "ndjson", "ipynb",
        "xml", "html", "htm", "xhtml", "svg", "css", "scss", "sass", "less",
        "kt", "kts", "java", "py", "pyi", "js", "mjs", "cjs", "ts", "tsx", "jsx",
        "c", "h", "cc", "cpp", "hpp", "cs", "go", "rs", "rb", "swift", "php", "lua", "r",
        "dart", "scala", "groovy", "gradle", "sh", "bash", "zsh", "fish", "ps1", "bat", "cmd",
        "sql", "yaml", "yml", "toml", "ini", "conf", "cfg", "properties", "env", "log",
        "diff", "patch", "proto", "graphql", "gql", "vue", "svelte", "tf", "hcl", "tfvars",
        "dockerfile", "makefile", "mk", "cmake", "tex", "bib", "pem"
    )
    private val archiveExtensions = setOf("zip", "jar", "apk", "aab", "aar", "war", "ear")
    private val supportedExtensions = textExtensions + setOf(
        "pdf", "docx", "xlsx", "pptx", "odt", "ods", "odp", "epub", "rtf"
    ) + archiveExtensions

    fun supports(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in supportedExtensions

    fun extract(context: Context, name: String, bytes: ByteArray, maxChars: Int = MAX_OUTPUT_CHARS): String {
        require(bytes.isNotEmpty()) { "is empty" }
        require(bytes.size <= MAX_BINARY_BYTES) { "is larger than the 20 MB document extraction limit" }
        val ext = name.substringAfterLast('.', "").lowercase()
        require(supports(name)) {
            when (ext) {
                "doc", "xls", "ppt" -> "uses a legacy Microsoft Office binary format that is not supported yet; save it as DOCX, XLSX or PPTX"
                else -> "is not a supported text/document/archive format"
            }
        }

        AppFileLogger.functionEvent(
            "Attachment", "extractDocument", "START",
            "extension=${ext.take(12)} sizeBytes=${bytes.size}"
        )
        val extractionStartedAt = SystemClock.elapsedRealtime()
        val rawText = try {
            when {
                ext == "pdf" || isPdf(bytes) -> pdf(context, bytes)
                ext == "docx" -> docx(bytes)
                ext == "xlsx" -> xlsx(bytes)
                ext == "pptx" -> pptx(bytes)
                ext == "odt" -> openDocument(bytes, "text")
                ext == "ods" -> openDocument(bytes, "spreadsheet")
                ext == "odp" -> openDocument(bytes, "presentation")
                ext == "epub" -> epub(bytes)
                ext == "rtf" -> rtf(bytes)
                ext in archiveExtensions || isZip(bytes) -> archive(bytes)
                ext in textExtensions -> decodeText(bytes)
                else -> throw IllegalArgumentException("has an unsupported file format")
            }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            AppFileLogger.functionEvent("Attachment", "extractDocument", "CANCELLED",
                "extension=${ext.take(12)} durationMs=${SystemClock.elapsedRealtime() - extractionStartedAt}")
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.functionEvent("Attachment", "extractDocument", "FAILED",
                "extension=${ext.take(12)} errorType=${error.javaClass.simpleName} durationMs=${SystemClock.elapsedRealtime() - extractionStartedAt}")
            AppFileLogger.warn("Attachment", "Document extraction failed (extension=${ext.take(12)}, type=${error.javaClass.simpleName}).")
            throw error
        }

        val clean = rawText
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
        if (clean.isBlank()) {
            val reason = when (ext) {
                "pdf" -> "has no extractable text after on-device OCR; the PDF may be image-only, password-protected, damaged, or its text could not be recognized"
                else -> "has no extractable text"
            }
            AppFileLogger.functionEvent("Attachment", "extractDocument", "FAILED",
                "extension=${ext.take(12)} reason=no_extracted_text durationMs=${SystemClock.elapsedRealtime() - extractionStartedAt}")
            throw IllegalArgumentException(reason)
        }
        val limit = maxChars.coerceIn(1, MAX_OUTPUT_CHARS)
        val result = if (clean.length > limit) {
            clean.take(limit) + "\n\n[Truncated: only the first $limit characters were included from $name]"
        } else clean
        AppFileLogger.functionEvent(
            "Attachment", "extractDocument", "SUCCESS",
            "extension=${ext.take(12)} extractedChars=${result.length} truncated=${clean.length > limit} durationMs=${SystemClock.elapsedRealtime() - extractionStartedAt}"
        )
        return result
    }

    private fun isPdf(bytes: ByteArray) =
        bytes.size > 4 && bytes[0] == '%'.code.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'D'.code.toByte() && bytes[3] == 'F'.code.toByte()

    private fun isZip(bytes: ByteArray) =
        bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()

    /**
     * Extract native PDF text page-by-page, then OCR sparse/image-only pages using the bundled
     * ML Kit Latin model. Page images are processed on-device, one at a time, and promptly recycled.
     */
    private fun pdf(context: Context, bytes: ByteArray): String {
        val startedAt = SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent("AttachmentOCR", "pdfExtraction", "START", "sizeBytes=${bytes.size}")
        PDFBoxResourceLoader.init(context.applicationContext)
        return try {
            PDDocument.load(ByteArrayInputStream(bytes)).use { doc ->
                require(!doc.isEncrypted) { "is password protected" }
                val pageCount = doc.numberOfPages
                val pagesToInspect = minOf(pageCount, MAX_PDF_PAGES_TO_INSPECT)
                val stripper = PDFTextStripper()
                val renderer = PDFRenderer(doc)
                val output = StringBuilder()
                var recognizer: TextRecognizer? = null
                var nativeTextPages = 0
                var ocrAttemptedPages = 0
                var ocrRecognizedPages = 0
                var ocrFailedPages = 0
                var ocrSkippedForSize = 0
                var ocrLimitReached = false
                try {
                    for (pageIndex in 0 until pagesToInspect) {
                        stripper.startPage = pageIndex + 1
                        stripper.endPage = pageIndex + 1
                        val nativeText = stripper.getText(doc).trim()
                        var pageText = nativeText
                        if (nativeText.length >= MIN_NATIVE_PAGE_TEXT_CHARS) {
                            nativeTextPages++
                        } else if (ocrAttemptedPages < MAX_OCR_PAGES_PER_PDF) {
                            val crop = doc.getPage(pageIndex).cropBox
                            val pageArea = (crop.width.toDouble() * crop.height.toDouble()).coerceAtLeast(1.0)
                            val boundedScale = sqrt(OCR_MAX_BITMAP_PIXELS / pageArea).toFloat()
                            val scale = minOf(OCR_MAX_RENDER_SCALE, boundedScale)
                            if (scale < OCR_MIN_RENDER_SCALE) {
                                ocrSkippedForSize++
                                AppFileLogger.warn("AttachmentOCR", "Skipped OCR for PDF page=${pageIndex + 1}: dimensions exceed the safe render limit.")
                            } else {
                                ocrAttemptedPages++
                                val pageStartedAt = SystemClock.elapsedRealtime()
                                AppFileLogger.functionEvent("AttachmentOCR", "pdfPageOcr", "START",
                                    "page=${pageIndex + 1}/$pageCount scale=$scale nativeChars=${nativeText.length}")
                                var bitmap: Bitmap? = null
                                try {
                                    val activeRecognizer = recognizer
                                        ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { recognizer = it }
                                    val pageBitmap = renderer.renderImage(pageIndex, scale)
                                    bitmap = pageBitmap
                                    val result = Tasks.await(
                                        activeRecognizer.process(InputImage.fromBitmap(pageBitmap, 0)),
                                        OCR_TIMEOUT_SECONDS,
                                        TimeUnit.SECONDS
                                    )
                                    val recognizedText = result.text.trim()
                                    if (recognizedText.isNotBlank()) {
                                        ocrRecognizedPages++
                                        if (recognizedText.length > nativeText.length) pageText = recognizedText
                                    }
                                    AppFileLogger.functionEvent("AttachmentOCR", "pdfPageOcr",
                                        if (recognizedText.isNotBlank()) "SUCCESS" else "EMPTY",
                                        "page=${pageIndex + 1} recognizedChars=${recognizedText.length} nativeChars=${nativeText.length} durationMs=${SystemClock.elapsedRealtime() - pageStartedAt}")
                                } catch (cancelled: java.util.concurrent.CancellationException) {
                                    AppFileLogger.functionEvent("AttachmentOCR", "pdfPageOcr", "CANCELLED",
                                        "page=${pageIndex + 1} durationMs=${SystemClock.elapsedRealtime() - pageStartedAt}")
                                    throw cancelled
                                } catch (interrupted: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    val cancelled = java.util.concurrent.CancellationException("PDF OCR interrupted")
                                    cancelled.initCause(interrupted)
                                    AppFileLogger.functionEvent("AttachmentOCR", "pdfPageOcr", "CANCELLED",
                                        "page=${pageIndex + 1} reason=thread_interrupted")
                                    throw cancelled
                                } catch (error: Exception) {
                                    ocrFailedPages++
                                    AppFileLogger.warn("AttachmentOCR",
                                        "OCR failed for PDF page=${pageIndex + 1} type=${error.javaClass.simpleName}.")
                                    AppFileLogger.functionEvent("AttachmentOCR", "pdfPageOcr", "FAILED",
                                        "page=${pageIndex + 1} errorType=${error.javaClass.simpleName} durationMs=${SystemClock.elapsedRealtime() - pageStartedAt}")
                                    if (nativeText.isBlank()) {
                                        pageText = "[On-device OCR could not read this PDF page (${error.javaClass.simpleName}).]"
                                    }
                                } finally {
                                    bitmap?.recycle()
                                }
                            }
                        } else {
                            ocrLimitReached = true
                        }
                        if (pageText.isNotBlank()) {
                            if (output.isNotEmpty()) output.append("\n\n")
                            output.append("--- PDF page ${pageIndex + 1} ---\n")
                            output.append(pageText)
                        }
                    }
                } finally {
                    recognizer?.close()
                }
                if (pageCount > pagesToInspect) {
                    output.append("\n\n[PDF inspection limited to the first $pagesToInspect of $pageCount pages.]")
                }
                if (ocrLimitReached) {
                    output.append("\n\n[On-device OCR was limited to $MAX_OCR_PAGES_PER_PDF sparse/image-only pages. Remaining sparse pages were not OCR processed.]")
                }
                if (ocrSkippedForSize > 0) {
                    output.append("\n\n[OCR skipped on $ocrSkippedForSize page(s) because their dimensions exceeded the safe rendering limit.]")
                }
                AppFileLogger.functionEvent("AttachmentOCR", "pdfExtraction", "SUCCESS",
                    "pages=$pageCount inspected=$pagesToInspect nativeTextPages=$nativeTextPages ocrAttempted=$ocrAttemptedPages ocrRecognized=$ocrRecognizedPages ocrFailed=$ocrFailedPages ocrSkippedForSize=$ocrSkippedForSize durationMs=${SystemClock.elapsedRealtime() - startedAt}")
                output.toString()
            }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            AppFileLogger.functionEvent("AttachmentOCR", "pdfExtraction", "CANCELLED",
                "durationMs=${SystemClock.elapsedRealtime() - startedAt}")
            throw cancelled
        } catch (e: IllegalArgumentException) {
            AppFileLogger.functionEvent("AttachmentOCR", "pdfExtraction", "FAILED",
                "errorType=${e.javaClass.simpleName} durationMs=${SystemClock.elapsedRealtime() - startedAt}")
            throw e
        } catch (e: Exception) {
            AppFileLogger.functionEvent("AttachmentOCR", "pdfExtraction", "FAILED",
                "errorType=${e.javaClass.simpleName} durationMs=${SystemClock.elapsedRealtime() - startedAt}")
            throw IllegalArgumentException("could not be read as a PDF (${e.message ?: e.javaClass.simpleName})")
        }
    }

    private data class ZipContent(
        val names: List<String>,
        val data: Map<String, ByteArray>,
        val oversized: Set<String>
    )

    /**
     * Reads ZIP entries with a cumulative expanded-size limit. Entries are never written to disk,
     * so ../ names and absolute paths cannot escape the attachment sandbox.
     */
    private fun readZip(
        bytes: ByteArray,
        maxExpandedBytes: Long = MAX_ARCHIVE_EXPANDED_BYTES,
        maxSelectedEntryBytes: Int = MAX_XML_ENTRY_BYTES,
        select: (String) -> Boolean
    ): ZipContent {
        val names = mutableListOf<String>()
        val data = linkedMapOf<String, ByteArray>()
        val oversized = linkedSetOf<String>()
        var expanded = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var count = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                count++
                require(count <= MAX_ARCHIVE_ENTRIES) { "contains more than $MAX_ARCHIVE_ENTRIES archive entries" }
                if (!entry.isDirectory) {
                    val safeName = entry.name.replace('\\', '/').take(240)
                    names += safeName
                    val selected = select(safeName)
                    val out = if (selected) ByteArrayOutputStream() else null
                    var entrySize = 0L
                    var tooLarge = false
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        entrySize += read
                        expanded += read
                        require(expanded <= maxExpandedBytes) {
                            "archive expands beyond the safe $maxExpandedBytes-byte inspection limit"
                        }
                        if (out != null && !tooLarge) {
                            if (entrySize <= maxSelectedEntryBytes) {
                                out.write(buffer, 0, read)
                            } else {
                                tooLarge = true
                            }
                        }
                    }
                    if (selected && tooLarge) oversized += safeName
                    else if (out != null) data[safeName] = out.toByteArray()
                }
                zip.closeEntry()
            }
        }
        return ZipContent(names, data, oversized)
    }

    private fun docx(bytes: ByteArray): String {
        val entry = readZip(bytes, select = { it == "word/document.xml" }).data["word/document.xml"]
            ?: throw IllegalArgumentException("is not a valid DOCX document or its main document XML is missing")
        return xmlText(entry.toString(Charsets.UTF_8), "word")
    }

    private fun pptx(bytes: ByteArray): String {
        val slides = readZip(bytes, select = {
            Regex("""ppt/slides/slide\d+\.xml""").matches(it)
        })
        require(slides.data.isNotEmpty()) { "is not a valid PPTX presentation or has no readable slides" }
        return slides.data.keys.sortedBy { it.substringAfterLast("slide").substringBefore('.').toIntOrNull() ?: Int.MAX_VALUE }
            .mapIndexed { index, path ->
                "Slide ${index + 1}\n" + xmlText(slides.data.getValue(path).toString(Charsets.UTF_8), "presentation")
            }.joinToString("\n\n")
    }

    private fun xlsx(bytes: ByteArray): String {
        val content = readZip(bytes, select = {
            it == "xl/sharedStrings.xml" || it == "xl/workbook.xml" ||
                Regex("""xl/worksheets/sheet\d+\.xml""").matches(it)
        })
        val sheets = content.data.filterKeys { Regex("""xl/worksheets/sheet\d+\.xml""").matches(it) }
            .toSortedMap(compareBy { it.substringAfterLast("sheet").substringBefore('.').toIntOrNull() ?: Int.MAX_VALUE })
        require(sheets.isNotEmpty()) { "is not a valid XLSX workbook or has no readable worksheets" }
        val shared = content.data["xl/sharedStrings.xml"]?.let(::sharedStrings).orEmpty()
        val sheetNames = content.data["xl/workbook.xml"]?.let(::xlsxSheetNames).orEmpty()
        return sheets.entries.mapIndexed { index, (path, xml) ->
            val label = sheetNames.getOrNull(index)?.ifBlank { "Sheet ${index + 1}" } ?: "Sheet ${index + 1}"
            "Worksheet: $label\n" + xlsxRows(xml.toString(Charsets.UTF_8), shared)
        }.joinToString("\n\n") +
            "\n\n[Workbook formulas are represented by saved/cached cell values; Oreshnik does not recalculate spreadsheet formulas.]"
    }

    private fun sharedStrings(bytes: ByteArray): List<String> {
        val parser = newXmlParser(bytes.toString(Charsets.UTF_8))
        val values = mutableListOf<String>()
        var inItem = false
        val current = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> if (parser.name == "si") {
                    inItem = true
                    current.setLength(0)
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> if (inItem) current.append(parser.text)
                XmlPullParser.END_TAG -> if (parser.name == "si") {
                    values += current.toString()
                    inItem = false
                }
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return values
    }

    private fun xlsxSheetNames(bytes: ByteArray): List<String> {
        val parser = newXmlParser(bytes.toString(Charsets.UTF_8))
        val names = mutableListOf<String>()
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> if (parser.name == "sheet") {
                    parser.getAttributeValue(null, "name")?.let(names::add)
                }
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return names
    }

    private fun xlsxRows(xml: String, shared: List<String>): String {
        val parser = newXmlParser(xml)
        val output = StringBuilder()
        var inRow = false
        var inCell = false
        var inValue = false
        var cellType = ""
        var cellColumn = 0
        var sequentialColumn = 0
        var cellValue = StringBuilder()
        var row = sortedMapOf<Int, String>()
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> {
                        inRow = true
                        sequentialColumn = 0
                        row = sortedMapOf()
                    }
                    "c" -> if (inRow) {
                        inCell = true
                        cellType = parser.getAttributeValue(null, "t").orEmpty()
                        cellColumn = columnIndex(parser.getAttributeValue(null, "r").orEmpty())
                            .takeIf { it >= 0 } ?: sequentialColumn
                        cellValue = StringBuilder()
                    }
                    "v", "t" -> if (inCell) inValue = true
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> if (inCell && inValue) cellValue.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    "v", "t" -> inValue = false
                    "c" -> if (inCell) {
                        val raw = cellValue.toString()
                        val value = if (cellType == "s") {
                            shared.getOrNull(raw.toIntOrNull() ?: -1) ?: raw
                        } else raw
                        row[cellColumn.coerceIn(0, 255)] = value
                        sequentialColumn = cellColumn + 1
                        inCell = false
                    }
                    "row" -> if (inRow) {
                        if (output.isNotEmpty()) output.append('\n')
                        val maxColumn = row.keys.maxOrNull() ?: -1
                        if (maxColumn >= 0) {
                            for (column in 0..maxColumn.coerceAtMost(255)) {
                                if (column > 0) output.append('\t')
                                output.append(row[column].orEmpty())
                            }
                        }
                        inRow = false
                    }
                }
                XmlPullParser.END_DOCUMENT -> break
            }
            require(output.length <= MAX_OUTPUT_CHARS * 2) { "worksheet text exceeds the extraction safety limit" }
        }
        return output.toString()
    }

    private fun columnIndex(reference: String): Int {
        val letters = reference.takeWhile { it.isLetter() }.uppercase()
        if (letters.isEmpty()) return -1
        var result = 0
        letters.forEach { char ->
            result = result * 26 + (char.code - 'A'.code + 1)
            if (result > 256) return 255
        }
        return (result - 1).coerceIn(0, 255)
    }

    private fun openDocument(bytes: ByteArray, type: String): String {
        val xml = readZip(bytes, select = { it == "content.xml" }).data["content.xml"]
            ?: throw IllegalArgumentException("is not a valid OpenDocument $type file or its content.xml is missing")
        return xmlText(xml.toString(Charsets.UTF_8), "odf")
    }

    private fun epub(bytes: ByteArray): String {
        val content = readZip(
            bytes,
            maxSelectedEntryBytes = 2 * 1024 * 1024,
            select = { it.endsWith(".xhtml", true) || it.endsWith(".html", true) || it.endsWith(".htm", true) }
        )
        require(content.data.isNotEmpty()) { "is not a valid EPUB book or has no readable XHTML/HTML chapters" }
        return content.data.entries.sortedBy { it.key }.map { (path, data) ->
            "Chapter source: $path\n" + htmlText(data.toString(Charsets.UTF_8))
        }.joinToString("\n\n")
    }

    private fun archive(bytes: ByteArray): String {
        val content = readZip(
            bytes,
            maxExpandedBytes = MAX_ARCHIVE_EXPANDED_BYTES,
            maxSelectedEntryBytes = 128 * 1024,
            select = { path ->
                val ext = path.substringAfterLast('.', "").lowercase()
                ext in textExtensions && !path.startsWith("__MACOSX/")
            }
        )
        require(content.names.isNotEmpty()) { "is not a readable ZIP archive" }
        val output = StringBuilder()
        output.appendLine("Archive inventory (${content.names.size} file entries):")
        content.names.take(400).forEach { name -> output.appendLine("- $name") }
        if (content.names.size > 400) output.appendLine("[Inventory truncated after 400 entries.]")
        content.oversized.take(40).forEach { output.appendLine("[Text preview skipped because the archive member is over 128 KB: $it]") }
        content.data.forEach { (path, data) ->
            val decoded = runCatching { decodeText(data) }.getOrNull() ?: return@forEach
            if (decoded.isBlank()) return@forEach
            if (output.length >= MAX_ARCHIVE_PREVIEW_CHARS) return@forEach
            output.append("\n--- Archive file: $path ---\n")
            output.append(decoded.take(20_000))
            if (decoded.length > 20_000) output.append("\n[member preview truncated]")
        }
        return output.toString().take(MAX_ARCHIVE_PREVIEW_CHARS)
    }

    private fun rtf(bytes: ByteArray): String {
        var source = bytes.toString(Charsets.ISO_8859_1)
        source = source.replace(Regex("""\\'([0-9a-fA-F]{2})""")) { match ->
            val value = match.groupValues[1].toInt(16)
            String(byteArrayOf(value.toByte()), Charset.forName("windows-1252"))
        }
        source = source.replace(Regex("""\\(par|line)\b ?"""), "\n")
            .replace(Regex("""\\tab\b ?"""), "\t")
            .replace(Regex("""\\~"""), " ")
            .replace(Regex("""\\[-_ ]"""), "")
            .replace(Regex("""\\[a-zA-Z]+-?\d* ?"""), "")
            .replace(Regex("""\\([{}\\])"""), "$1")
            .replace(Regex("""\{\\\*[^{}]*}"""), "")
            .replace("{", "").replace("}", "")
        return source
    }

    private fun decodeText(bytes: ByteArray): String {
        if (bytes.any { it == 0.toByte() }) {
            // UTF-16 text frequently contains zero bytes; decode it when a BOM is present.
            if (bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) {
                return bytes.copyOfRange(2, bytes.size).toString(Charsets.UTF_16LE)
            }
            if (bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()) {
                return bytes.copyOfRange(2, bytes.size).toString(Charsets.UTF_16BE)
            }
            throw IllegalArgumentException("contains binary data and is not a supported text file")
        }
        val start = if (bytes.size >= 3 && bytes[0] == 0xef.toByte() &&
            bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte()) 3 else 0
        return bytes.copyOfRange(start, bytes.size).toString(Charsets.UTF_8)
    }

    private fun htmlText(html: String): String = html
        .replace(Regex("""(?is)<(script|style)[^>]*>.*?</\1>"""), " ")
        .replace(Regex("""(?i)<br\s*/?>|</(p|div|li|h[1-6]|tr|section|article)>"""), "\n")
        .replace(Regex("""(?i)</t[dh]>"""), "\t")
        .replace(Regex("""<[^>]+>"""), " ")
        .replace("&nbsp;", " ").replace("&#160;", " ")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&")
        .replace(Regex("""[ \t]+"""), " ")

    private fun newXmlParser(xml: String): XmlPullParser {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        parser.setInput(StringReader(xml))
        return parser
    }

    private fun xmlText(xml: String, mode: String): String {
        val parser = newXmlParser(xml)
        val output = StringBuilder()
        val paragraphTags = when (mode) {
            "word", "presentation" -> setOf("p")
            else -> setOf("p", "h")
        }
        val cellTags = if (mode == "word") setOf("tc") else setOf("table-cell")
        val rowTags = if (mode == "word") setOf("tr") else setOf("table-row")
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    in paragraphTags -> {
                        if (output.isNotEmpty() && output.last() != '\n') output.append('\n')
                    }
                    "tab" -> output.append('\t')
                    "br", "cr" -> output.append('\n')
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> output.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    in paragraphTags -> output.append('\n')
                    in cellTags -> output.append('\t')
                    in rowTags -> output.append('\n')
                }
                XmlPullParser.END_DOCUMENT -> break
            }
            require(output.length <= MAX_OUTPUT_CHARS * 2) { "document text exceeds the extraction safety limit" }
        }
        return output.toString()
    }
}
