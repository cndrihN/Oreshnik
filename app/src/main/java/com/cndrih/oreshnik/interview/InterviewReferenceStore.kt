package com.cndrih.oreshnik.interview

import android.content.Context
import android.net.Uri
import com.cndrih.oreshnik.projects.DocumentTextExtractor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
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
 * to the currently selected AI provider, and only after the user explicitly starts an interview.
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
        val cleanName = name.trim().take(180).ifBlank { "Reference document" }
        val isImage = mimeType.startsWith("image/") ||
            cleanName.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
        require(isImage || DocumentTextExtractor.supports(cleanName)) {
            "This file type cannot be extracted yet. Use PDF, DOCX, XLSX, PPTX, ODT, ODS, ODP, EPUB, RTF, TXT, CSV, Markdown or a supported ZIP/text archive."
        }
        val current = list()
        if (current.any { it.uri == normalized }) return false
        require(current.size < MAX_DOCUMENTS) { "A maximum of $MAX_DOCUMENTS interview reference documents is supported." }
        persist(current + InterviewReferenceDocument(normalized, cleanName, mimeType, System.currentTimeMillis()))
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
                "[Reference extraction failed: ${error.message ?: error.javaClass.simpleName}]"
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
        if (doc.mimeType.startsWith("image/") || extension in IMAGE_EXTENSIONS) {
            return recognizeImage(uri)
        }
        val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                require(total <= MAX_FILE_BYTES) { "Reference file exceeds the 20 MB extraction limit." }
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        } ?: error("Android could not open the document.")
        return DocumentTextExtractor.extract(app, doc.name, bytes, MAX_FILE_CHARS)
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
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic")
    }
}
