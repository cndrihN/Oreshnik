package com.cndrih.oreshnik.interview

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class InterviewReferenceDocument(
    val uri: String,
    val name: String,
    val mimeType: String,
    val addedAt: Long
)

/**
 * Private list of user-selected interview reference files. Only extracted text is sent
 * to the currently selected AI provider, and only when the user starts the interview assistant.
 */
class InterviewReferenceStore(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("interview_reference_documents", Context.MODE_PRIVATE)

    fun list(): List<InterviewReferenceDocument> = runCatching {
        val json = JSONArray(prefs.getString(KEY_DOCUMENTS, "[]"))
        (0 until json.length()).mapNotNull { index ->
            val item = json.optJSONObject(index) ?: return@mapNotNull null
            InterviewReferenceDocument(
                uri = item.optString("uri"),
                name = item.optString("name", "Reference document"),
                mimeType = item.optString("mimeType"),
                addedAt = item.optLong("addedAt")
            ).takeIf { it.uri.isNotBlank() }
        }
    }.getOrDefault(emptyList())

    fun add(uri: Uri, name: String, mimeType: String): Boolean {
        val normalized = uri.toString()
        require(normalized.startsWith("content://")) { "Choose a document from Android's file picker." }
        val current = list()
        if (current.any { it.uri == normalized }) return false
        require(current.size < MAX_DOCUMENTS) { "A maximum of $MAX_DOCUMENTS interview reference documents is supported." }
        val cleanName = name.trim().take(180).ifBlank { "Reference document" }
        val extension = cleanName.substringAfterLast('.', "").lowercase()
        require(extension in SUPPORTED_EXTENSIONS || mimeType.startsWith("image/") ||
            mimeType in setOf("text/plain", "text/csv", "application/pdf")) {
            "Supported references: PDF, DOCX, XLSX, common image formats, TXT, CSV and Markdown."
        }
        val updated = current + InterviewReferenceDocument(normalized, cleanName, mimeType, System.currentTimeMillis())
        persist(updated)
        return true
    }

    fun remove(uri: String): Boolean {
        val current = list()
        val removed = current.firstOrNull { it.uri == uri } ?: return false
        persist(current.filterNot { it.uri == uri })
        runCatching {
            app.contentResolver.releasePersistableUriPermission(
                Uri.parse(removed.uri),
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        return true
    }

    suspend fun extractAll(maxChars: Int = MAX_CONTEXT_CHARS): String = withContext(Dispatchers.IO) {
        val docs = list()
        if (docs.isEmpty()) return@withContext ""
        val output = StringBuilder()
        for (doc in docs) {
            if (output.length >= maxChars) break
            val extracted = runCatching { extract(doc) }.getOrElse { error ->
                "[The reference file could not be read: ${error.message ?: error.javaClass.simpleName}]"
            }
            if (extracted.isBlank()) continue
            if (output.isNotEmpty()) output.append("\n\n")
            output.append("### ").append(doc.name).append("\n")
            val remaining = (maxChars - output.length).coerceAtLeast(0)
            output.append(extracted.take(remaining))
        }
        output.toString()
    }

    private suspend fun extract(doc: InterviewReferenceDocument): String {
        val uri = Uri.parse(doc.uri)
        val extension = doc.name.substringAfterLast('.', "").lowercase()
        if (extension in IMAGE_EXTENSIONS || doc.mimeType.startsWith("image/")) {
            return recognizeImage(uri)
        }
        val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                require(total <= MAX_FILE_BYTES) { "Reference file exceeds the 20 MB extraction limit." }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        } ?: error("Android could not open the document.")
        return when (extension) {
            "pdf" -> extractPdf(bytes)
            "docx" -> extractDocx(bytes)
            "xlsx" -> extractXlsx(bytes)
            "txt", "md", "csv", "json", "xml", "html", "htm" ->
                bytes.toString(Charsets.UTF_8).take(MAX_FILE_CHARS)
            else -> error("This file type is stored but does not have a text extractor yet.")
        }.take(MAX_FILE_CHARS)
    }

    private fun extractPdf(bytes: ByteArray): String {
        val document = PDDocument.load(bytes)
        return try {
            PDFTextStripper().getText(document)
        } finally {
            document.close()
        }
    }

    private fun extractDocx(bytes: ByteArray): String {
        val xml = unzipEntry(bytes, "word/document.xml") ?: error("The DOCX document body was not found.")
        return Regex("""(?is)<w:t\\b[^>]*>(.*?)</w:t>""").findAll(xml)
            .joinToString(" ") { decodeXml(it.groupValues[1]) }
            .ifBlank { stripXml(xml) }
    }

    private fun extractXlsx(bytes: ByteArray): String {
        val entries = unzipEntries(bytes)
        val shared = entries["xl/sharedStrings.xml"]?.let { xml ->
            Regex("""(?is)<si\\b[^>]*>(.*?)</si>""").findAll(xml).map { cell ->
                Regex("""(?is)<t\\b[^>]*>(.*?)</t>""").findAll(cell.groupValues[1])
                    .joinToString("") { decodeXml(it.groupValues[1]) }
            }.toList()
        }.orEmpty()
        val sheets = entries.filterKeys { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
            .toSortedMap()
        val result = StringBuilder()
        sheets.forEach { (name, xml) ->
            result.append("Sheet ").append(name.substringAfterLast('/')).append(":\n")
            Regex("""(?is)<row\\b[^>]*>(.*?)</row>""").findAll(xml).forEach { row ->
                val values = Regex("""(?is)<c\\b([^>]*)>(.*?)</c>""").findAll(row.groupValues[1]).mapNotNull { cell ->
                    val attrs = cell.groupValues[1]
                    val body = cell.groupValues[2]
                    val value = Regex("""(?is)<v\\b[^>]*>(.*?)</v>""").find(body)?.groupValues?.get(1)
                        ?: Regex("""(?is)<t\\b[^>]*>(.*?)</t>""").find(body)?.groupValues?.get(1)
                        ?: return@mapNotNull null
                    val decoded = decodeXml(value)
                    val resolved = if (Regex("""(?i)\\bt=["']s["']""").containsMatchIn(attrs)) {
                        shared.getOrNull(decoded.toIntOrNull() ?: -1).orEmpty()
                    } else decoded
                    resolved.takeIf { it.isNotBlank() }
                }.toList()
                if (values.isNotEmpty()) result.append(values.joinToString(" | ")).append('\n')
            }
        }
        return result.toString().ifBlank { "No readable worksheet cell values were found." }
    }

    private fun unzipEntry(bytes: ByteArray, wanted: String): String? = unzipEntries(bytes)[wanted]

    private fun unzipEntries(bytes: ByteArray): Map<String, String> {
        val entries = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory && (entry.name == "word/document.xml" ||
                    entry.name == "xl/sharedStrings.xml" ||
                    (entry.name.startsWith("xl/worksheets/sheet") && entry.name.endsWith(".xml")))) {
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_FILE_BYTES) { "Compressed document expands beyond the safe extraction limit." }
                        out.write(buffer, 0, read)
                    }
                    entries[entry.name] = out.toString(Charsets.UTF_8.name())
                }
                zip.closeEntry()
            }
        }
        return entries
    }

    private fun stripXml(xml: String): String = decodeXml(
        xml.replace(Regex("""(?is)<[^>]+>"""), " ").replace(Regex("""\\s+"""), " ")
    ).trim()

    private fun decodeXml(value: String): String = value
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace(Regex("""&#(x[0-9a-fA-F]+|[0-9]+);""")) { match ->
            val raw = match.groupValues[1]
            val point = runCatching { if (raw.startsWith("x", true)) raw.substring(1).toInt(16) else raw.toInt() }
                .getOrDefault(0xfffd)
            if (point in 1..0x10ffff) String(Character.toChars(point)) else " "
        }

    private suspend fun recognizeImage(uri: Uri): String = suspendCancellableCoroutine { continuation ->
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val task = runCatching { recognizer.process(InputImage.fromFilePath(app, uri)) }
            .getOrElse { error ->
                recognizer.close()
                continuation.resumeWithException(error)
                return@suspendCancellableCoroutine
            }
        task.addOnSuccessListener { result ->
            if (continuation.isActive) continuation.resume(result.text)
            recognizer.close()
        }
        task.addOnFailureListener { error ->
            if (continuation.isActive) continuation.resumeWithException(error)
            recognizer.close()
        }
        task.addOnCanceledListener {
            if (continuation.isActive) continuation.cancel()
            recognizer.close()
        }
    }

    private fun persist(items: List<InterviewReferenceDocument>) {
        val json = JSONArray()
        items.forEach { doc ->
            json.put(JSONObject().put("uri", doc.uri).put("name", doc.name)
                .put("mimeType", doc.mimeType).put("addedAt", doc.addedAt))
        }
        check(prefs.edit().putString(KEY_DOCUMENTS, json.toString()).commit()) {
            "Unable to save the interview reference document list."
        }
    }

    companion object {
        const val MAX_DOCUMENTS = 12
        private const val KEY_DOCUMENTS = "reference_documents"
        private const val MAX_FILE_BYTES = 20 * 1024 * 1024
        private const val MAX_FILE_CHARS = 18_000
        private const val MAX_CONTEXT_CHARS = 32_000
        private val SUPPORTED_EXTENSIONS = setOf("pdf", "docx", "xlsx", "txt", "md", "csv", "json", "xml", "html", "htm")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic")
    }
}
