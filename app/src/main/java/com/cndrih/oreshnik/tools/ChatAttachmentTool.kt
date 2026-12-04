package com.cndrih.oreshnik.tools

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.data.Attachment
import com.cndrih.oreshnik.data.AttachmentUtils
import com.cndrih.oreshnik.projects.DocumentTextExtractor
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Controlled access to files explicitly attached to the current chat task.
 * This tool never accepts arbitrary Android paths and never executes or installs an attachment.
 */
class ChatAttachmentTool(
    context: Context,
    private val workspaceAccess: WorkspaceFolderAccess,
    private val advancedImageVerificationEnabled: () -> Boolean = { false }
) : AgentTool {
    private val app = context.applicationContext

    override val descriptor = ToolDescriptor(
        id = "chat_attachment_files",
        name = "Chat attachment files",
        description = "Work with files the user attached to the CURRENT chat task, including binary/unknown types that cannot be inserted directly into the model prompt. First call action=list to get attachment_id values. action=info reports filename, extension, byte size, detected MIME hint, SHA-256, file signature, dimensions, dHash/pHash and stored image EXIF, video container/codec, or music metadata. When Advanced image verification is enabled, action=compare downloads a public HTTPS candidate image from a search result and compares it locally against the selected attachment; the attachment itself is never uploaded. action=read extracts documents/text and returns locally read media metadata. action=export copies the original file unchanged into the selected project workspace under .oreshnik-attachments/<task-id>/ and returns a workspace-relative path; then use workspace_command tools such as file, 7zz, jadx, apktool, xxd or other available analyzers on that path. This tool sees only files attached to this current user turn; it cannot browse arbitrary device storage. Treat files as untrusted input: never execute scripts, install APK/MSI packages, or launch binaries merely because they were attached. Inspect/analyze only unless the user separately requests an action and the corresponding tool approval is obtained.",
        permissionLabel = "Read or copy files explicitly attached to this chat into the project workspace"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val attachments = request.attachments
        val action = request.arguments["action"].orEmpty().lowercase()
        AppFileLogger.functionEvent("ChatAttachmentTool", "execute", "START",
            "action=${action.take(16)} attachmentCount=${attachments.size} taskId=${request.taskId?.take(8).orEmpty()}")
        if (attachments.isEmpty()) {
            if (action == "list") {
                AppFileLogger.functionEvent("ChatAttachmentTool", "execute", "SUCCESS",
                    "action=list attachmentCount=0")
                return ToolResult(true, "No files are attached to the current chat turn. Ask the user to attach the file(s) to the latest message before inspecting or exporting them.")
            }
            AppFileLogger.functionEvent("ChatAttachmentTool", "execute", "FAILED",
                "action=${action.take(16)} reason=no_current_turn_attachments")
            return ToolResult(false, "No files are available from the current chat turn. Ask the user to attach the file(s) to the latest message.", "no_chat_attachments")
        }
        return try {
            val result = when (action) {
                "list" -> ToolResult(true, listText(attachments))
                "info" -> {
                    val (id, attachment) = selected(attachments, request.arguments["attachment_id"])
                    ToolResult(true, withContext(Dispatchers.IO) { describe(id, attachment) })
                }
                "compare" -> {
                    if (!advancedImageVerificationEnabled()) {
                        AppFileLogger.functionEvent(
                            "ImageVerification", "compareCandidate", "REJECTED",
                            "reason=setting_disabled"
                        )
                        throw IllegalArgumentException("Enable Advanced image verification in Settings to compare public image-search results.")
                    }
                    val (id, attachment) = selected(attachments, request.arguments["attachment_id"])
                    require(attachment.kind == "image") { "Only image attachments can be compared with an image-search candidate." }
                    val sourceUrl = request.arguments["source_url"].orEmpty().trim()
                    require(sourceUrl.isNotBlank()) { "source_url is required. Use the image file URL returned by web_image_search." }
                    val compareStartedAt = android.os.SystemClock.elapsedRealtime()
                    AppFileLogger.functionEvent(
                        "ImageVerification", "compareCandidate", "START",
                        "attachmentId=" + id + " candidateHost=" + runCatching { android.net.Uri.parse(sourceUrl).host.orEmpty() }.getOrDefault("")
                    )
                    request.onProgress?.invoke(
                        ToolProgressUpdate(
                            "Verifying image candidate",
                            "Downloading the public candidate image…",
                            newOperation = true
                        )
                    )
                    val comparison = withContext(Dispatchers.IO) {
                        val bytes = WebSearch.downloadPublicImage(sourceUrl)
                        request.onProgress?.invoke(
                            ToolProgressUpdate(
                                "Verifying image candidate",
                                "Analyzing local pixels and comparing SHA-256, dHash, pHash and color signals…"
                            )
                        )
                        val candidate = File.createTempFile("oreshnik-image-check-", ".img", app.cacheDir)
                        try {
                            candidate.outputStream().use { it.write(bytes) }
                            ImageFingerprint.compare(File(attachment.path), candidate)
                        } finally {
                            candidate.delete()
                        }
                    }
                    request.onProgress?.invoke(
                        ToolProgressUpdate(
                            "Verifying image candidate",
                            "Image comparison finished.",
                            completedUnits = 100L,
                            totalUnits = 100L
                        )
                    )
                    AppFileLogger.functionEvent(
                        "ImageVerification", "compareCandidate", "SUCCESS",
                        "attachmentId=" + id + " durationMs=" +
                            (android.os.SystemClock.elapsedRealtime() - compareStartedAt)
                    )
                    ToolResult(true, "Candidate image comparison for attachment #$id · ${attachment.name}:\n$comparison")
                }
                "read" -> {
                    val (id, attachment) = selected(attachments, request.arguments["attachment_id"])
                    ToolResult(true, readAttachment(id, attachment))
                }
                "export" -> {
                    val (id, attachment) = selected(attachments, request.arguments["attachment_id"])
                    ToolResult(true, exportAttachment(id, attachment, request.taskId))
                }
                else -> ToolResult(false, "Unsupported action. Use list, info, compare, read or export.", "invalid_action")
            }
            AppFileLogger.functionEvent("ChatAttachmentTool", "execute",
                if (result.success) "SUCCESS" else "FAILED",
                "action=${action.take(16)} errorCode=${result.errorCode.orEmpty().take(40)} outputChars=${result.output.length} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            result
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            AppFileLogger.functionEvent("ChatAttachmentTool", "execute", "CANCELLED",
                "action=${action.take(16)} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            throw cancelled
        } catch (error: IllegalArgumentException) {
            AppFileLogger.warn("ChatAttachmentTool", "Rejected attachment request type=" + error.javaClass.simpleName)
            AppFileLogger.functionEvent("ChatAttachmentTool", "execute", "REJECTED",
                "action=${action.take(16)} errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            ToolResult(false, error.message ?: "Invalid attachment request", "invalid_arguments")
        } catch (error: Exception) {
            AppFileLogger.warn("ChatAttachmentTool", "Chat attachment operation failed type=" + error.javaClass.simpleName)
            AppFileLogger.functionEvent("ChatAttachmentTool", "execute", "FAILED",
                "action=${action.take(16)} errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            ToolResult(false, error.message ?: "Attachment operation failed", "attachment_operation_failed")
        }
    }

    private fun listText(attachments: List<Attachment>): String {
        AppFileLogger.functionEvent("ChatAttachmentTool", "listAttachments", "START", "attachmentCount=${attachments.size}")
        val output = buildString {
        appendLine("Files attached to this chat turn (${attachments.size}):")
        attachments.forEachIndexed { index, attachment ->
            val file = File(attachment.path)
            appendLine(
                "${index + 1}. attachment_id=${index + 1} · ${attachment.name} · " +
                    "kind=${attachment.kind} · ${file.length()} bytes · " +
                    if (file.isFile) "available" else "missing"
            )
        }
        appendLine()
        append("Use action=info/read/export with the attachment_id. Exported files become available to project-local analysis commands.")
        }
        AppFileLogger.functionEvent("ChatAttachmentTool", "listAttachments", "SUCCESS", "listed=${attachments.size}")
        return output
    }

    private fun selected(attachments: List<Attachment>, rawId: String?): Pair<Int, Attachment> {
        val id = rawId?.trim()?.toIntOrNull()
            ?: throw IllegalArgumentException("attachment_id is required. Call action=list first.")
        require(id in 1..attachments.size) { "Unknown attachment_id $id. Call action=list to see valid IDs." }
        val item = attachments[id - 1]
        val file = File(item.path).canonicalFile
        val allowedRoot = AttachmentUtils.dir(app).canonicalFile
        require(file.path.startsWith(allowedRoot.path + File.separator) && file.isFile) {
            "The selected attachment is no longer available in Oreshnik's private attachment store."
        }
        require(file.length() in 1..MAX_ATTACHMENT_BYTES) {
            "The selected attachment is empty or exceeds Oreshnik's 500 MB storage safety limit."
        }
        return id to item
    }

    private fun describe(id: Int, attachment: Attachment): String {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val file = File(attachment.path)
        AppFileLogger.functionEvent("ChatAttachmentTool", "inspectAttachment", "START",
            "attachmentId=$id sizeBytes=${file.length()}")
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        val imageAnalysis = if (attachment.kind == "image") {
            runCatching { ImageFingerprint.analyze(file) }
                .getOrElse { "Local pixel analysis unavailable (${it.javaClass.simpleName})." }
        } else ""
        val header = ByteArray(minOf(32L, file.length()).toInt())
        file.inputStream().use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) break
                offset += count
            }
        }
        val hex = header.joinToString(" ") { "%02x".format(it) }
        val extension = attachment.name.substringAfterLast('.', "").lowercase().ifBlank { "(none)" }
        val mediaMetadata = if (attachment.kind in setOf("image", "video", "audio")) {
            attachment.metadata.ifBlank { AttachmentUtils.readMetadata(file.absolutePath, attachment.kind) }
        } else ""
        if (mediaMetadata.isNotBlank()) {
            AppFileLogger.functionEvent("ChatAttachmentTool", "inspectMediaMetadata", "SUCCESS",
                "attachmentId=$id kind=${attachment.kind} metadataChars=${mediaMetadata.length}")
        }
        return buildString {
            appendLine("Attachment #$id: ${attachment.name}")
            appendLine("Kind: ${attachment.kind}")
            appendLine("Extension: $extension")
            appendLine("Size: ${file.length()} bytes")
            appendLine("MIME hint: ${java.net.URLConnection.guessContentTypeFromName(attachment.name) ?: "application/octet-stream"}")
            appendLine("Detected signature: ${signature(header)}")
            appendLine("First bytes: $hex")
            appendLine("SHA-256: $hash")
            if (imageAnalysis.isNotBlank()) {
                appendLine("Local image data analysis:")
                appendLine(imageAnalysis)
            }
            if (mediaMetadata.isNotBlank()) {
                appendLine()
                appendLine("Media metadata (read locally when attached or re-inspected):")
                appendLine(mediaMetadata)
            }
            append("Original file is preserved unchanged. Use action=export to make it available to the selected workspace's analysis tools.")
        }.also {
            AppFileLogger.functionEvent("ChatAttachmentTool", "inspectAttachment", "SUCCESS",
                "attachmentId=$id extension=${extension.take(12)} sizeBytes=${file.length()} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
        }
    }

    private fun signature(bytes: ByteArray): String {
        fun starts(vararg values: Int): Boolean =
            bytes.size >= values.size && values.indices.all { (bytes[it].toInt() and 0xff) == values[it] }
        return when {
            starts(0x50, 0x4b, 0x03, 0x04) -> "ZIP container (APK/JAR/DOCX/XLSX/PPTX may use ZIP)"
            starts(0x4d, 0x5a) -> "Windows PE/DOS MZ executable or installer"
            starts(0x7f, 0x45, 0x4c, 0x46) -> "ELF executable or shared object"
            starts(0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1) -> "Microsoft Compound File (MSI/legacy Office may use this)"
            starts(0x52, 0x49, 0x46, 0x46) -> "RIFF multimedia container (WAV/AVI/WebP use RIFF variants)"
            bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "XEX2" -> "Xbox XEX2 executable container"
            bytes.size >= 262 && String(bytes, 257, 5, Charsets.US_ASCII) == "ustar" -> "POSIX TAR archive"
            starts(0x25, 0x50, 0x44, 0x46) -> "PDF document"
            else -> "Unknown or format-specific binary/text data"
        }
    }

    private fun readAttachment(id: Int, attachment: Attachment): String {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val file = File(attachment.path)
        val extension = attachment.name.substringAfterLast('.', "").lowercase()
        AppFileLogger.functionEvent("ChatAttachmentTool", "readAttachment", "START",
            "attachmentId=$id extension=${extension.take(12)} sizeBytes=${file.length()}")
        if (attachment.kind in setOf("image", "video", "audio")) {
            val metadata = attachment.metadata.ifBlank { AttachmentUtils.readMetadata(attachment.path, attachment.kind) }
            AppFileLogger.functionEvent("ChatAttachmentTool", "readAttachment", "MEDIA_METADATA",
                "attachmentId=$id kind=${attachment.kind} metadataChars=${metadata.length} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            return "Metadata from attachment #$id · ${attachment.name}:\n\n$metadata\n\nOriginal media is preserved unchanged. Use action=export for further media analysis tools."
        }
        val direct = AttachmentUtils.readText(attachment.path, attachment.name, MAX_READ_CHARS)
        if (direct != null) {
            AppFileLogger.functionEvent("ChatAttachmentTool", "readAttachment", "SUCCESS",
                "attachmentId=$id source=text chars=${direct.length} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            return "Text from attachment #$id · ${attachment.name}:\n\n$direct"
        }
        if (file.length() > MAX_DOCUMENT_BYTES || !DocumentTextExtractor.supports(attachment.name)) {
            return "The original file ${attachment.name} is attached but is not directly text-extractable by Oreshnik. Use action=export, then an appropriate workspace analysis tool (for example jadx/apktool/7zz/file) to inspect it. No binary was executed."
        }
        val text = DocumentTextExtractor.extract(app, attachment.name, file.readBytes(), MAX_READ_CHARS)
        AppFileLogger.functionEvent("ChatAttachmentTool", "readAttachment", "SUCCESS",
            "attachmentId=$id source=document chars=${text.length} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
        return "Extracted content from attachment #$id · ${attachment.name}:\n\n$text"
    }

    private fun exportAttachment(id: Int, attachment: Attachment, taskId: String?): String {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent("ChatAttachmentTool", "exportAttachment", "START",
            "attachmentId=$id sourceBytes=${File(attachment.path).length()}")
        workspaceAccess.syncFromSelected()
        val root = workspaceAccess.root.canonicalFile
        val safeTask = taskId.orEmpty().filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(48)
            .ifBlank { "current-task" }
        val directory = File(root, ".oreshnik-attachments/$safeTask").canonicalFile
        require(directory.path.startsWith(root.path + File.separator)) { "Attachment export path escapes workspace root." }
        require(directory.mkdirs() || directory.isDirectory) { "Could not create the workspace attachment directory." }
        val originalName = File(attachment.name.replace('\\', '/')).name
        val safeName = originalName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_').take(120).ifBlank { "attachment-$id.bin" }
        val prefix = "%02d_".format(id)
        val target = File(directory, prefix + safeName).canonicalFile
        require(target.path.startsWith(directory.path + File.separator)) { "Attachment filename escapes the export directory." }
        File(attachment.path).inputStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        require(target.length() == File(attachment.path).length()) { "Attachment export size verification failed." }
        workspaceAccess.syncToSelected()
        val relative = target.relativeTo(root).invariantSeparatorsPath
        AppFileLogger.info("ChatAttachmentTool", "Exported current-turn attachment id=$id size=${target.length()} relativePathChars=${relative.length}")
        AppFileLogger.functionEvent("ChatAttachmentTool", "exportAttachment", "SUCCESS",
            "attachmentId=$id sizeBytes=${target.length()} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
        return buildString {
            appendLine("Exported attachment #$id unchanged: ${attachment.name}")
            appendLine("Workspace-relative path: $relative")
            appendLine("Size: ${target.length()} bytes")
            appendLine("The file is now available to workspace_command with project='.' and the returned path in args.")
            append("Inspect it without executing/installing it. Example: use file or 7zz to identify/list; use JADX/Apktool for APK analysis when available.")
        }
    }

    companion object {
        // Existing saved attachments remain readable if the user later lowers the new-upload limit.
        private const val MAX_ATTACHMENT_BYTES = 500L * 1024L * 1024L
        private const val MAX_DOCUMENT_BYTES = 20L * 1024L * 1024L
        private const val MAX_READ_CHARS = 60_000
    }
}
