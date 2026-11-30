package com.cndrih.oreshnik.projects

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/** Turns an uploaded file into plain text for project context: PDF, DOCX or any text/code file. */
object DocumentTextExtractor {
    private const val MAX_BINARY_BYTES = 20_000_000

    fun extract(context: Context, name: String, bytes: ByteArray): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        val text = when {
            ext == "pdf" || isPdf(bytes) -> pdf(context, bytes)
            ext == "docx" || isZip(bytes) && ext != "" && ext != "txt" -> docx(bytes)
            else -> {
                require(bytes.size <= ProjectStore.MAX_FILE_CHARS) { "is larger than ${ProjectStore.MAX_FILE_CHARS / 1000} KB" }
                require(bytes.none { it == 0.toByte() }) { "is a binary file; supported types are PDF, DOCX and text/code files" }
                String(bytes, Charsets.UTF_8)
            }
        }
        val clean = text.replace("\r\n", "\n").replace(Regex("\n{3,}"), "\n\n").trim()
        require(clean.isNotBlank()) { "has no extractable text (scanned or image-only documents are not supported)" }
        return if (clean.length > ProjectStore.MAX_FILE_CHARS)
            clean.take(ProjectStore.MAX_FILE_CHARS) + "\n\n[Truncated: only the first ${ProjectStore.MAX_FILE_CHARS / 1000}K characters were kept]"
        else clean
    }

    private fun isPdf(b: ByteArray) = b.size > 4 && b[0] == '%'.code.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'D'.code.toByte() && b[3] == 'F'.code.toByte()
    private fun isZip(b: ByteArray) = b.size > 4 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()

    private fun pdf(context: Context, bytes: ByteArray): String {
        require(bytes.size <= MAX_BINARY_BYTES) { "is larger than 20 MB" }
        PDFBoxResourceLoader.init(context.applicationContext)
        return try {
            PDDocument.load(ByteArrayInputStream(bytes)).use { doc ->
                require(!doc.isEncrypted) { "is password protected" }
                PDFTextStripper().getText(doc)
            }
        } catch (e: IllegalArgumentException) { throw e
        } catch (e: Exception) { throw IllegalArgumentException("could not be read as a PDF (${e.message})") }
    }

    private fun docx(bytes: ByteArray): String {
        require(bytes.size <= MAX_BINARY_BYTES) { "is larger than 20 MB" }
        var xml: String? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "word/document.xml") { xml = zip.readBytes().toString(Charsets.UTF_8); break }
            }
        }
        val doc = xml ?: throw IllegalArgumentException("is not a valid DOCX document")
        return doc
            .replace(Regex("<w:tab\\s*/>"), "\t")
            .replace(Regex("<w:(br|cr)\\b[^>]*/>"), "\n")
            .replace(Regex("</w:p>"), "\n")
            .replace(Regex("</w:tc>"), "\t")
            .replace(Regex("<[^>]+>"), "")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    }
}
