package com.cndrih.oreshnik.data

import android.net.Uri
import java.io.File

/**
 * A typed item shown inside an assistant reply. Result metadata is stored separately from
 * the model transcript so previews and file icons survive closing and reopening a conversation.
 *
 * URLs and descriptions are treated as untrusted display data. Only validated HTTP(S) links
 * are opened, and the chat UI routes every external link through its existing safety dialog.
 */
data class RichResult(
    val kind: String,
    val title: String,
    val description: String = "",
    /** Page/watch/download URL. */
    val url: String = "",
    /** Small image URL used only for the in-card preview. */
    val previewUrl: String = "",
    /** Direct media URL when the page URL is not itself the media. */
    val sourceUrl: String = "",
    val source: String = "",
    val mimeType: String = "",
    val extension: String = "",
    /** Android package name for an installed-app result. */
    val packageName: String = "",
    /** App-private workspace mirror path for a local file result. */
    val localPath: String = "",
    val sizeBytes: Long = 0L,
    /** Original search page used by the final "See more" deck card. */
    val searchUrl: String = ""
) {
    val formatLabel: String
        get() = when (kind) {
            "app" -> "APP"
            "image" -> extension.ifBlank { "IMAGE" }.uppercase()
            "video" -> extension.ifBlank { "VIDEO" }.uppercase()
            "audio" -> extension.ifBlank { "AUDIO" }.uppercase()
            else -> extension.ifBlank { mimeType.substringAfter('/').ifBlank { "FILE" } }.uppercase()
        }.take(8)

    val isRemote: Boolean get() = isHttpUrl(url) || isHttpUrl(sourceUrl)
    val isLocal: Boolean get() = localPath.isNotBlank()

    companion object {
        private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "avif", "heic", "svg")
        private val videoExtensions = setOf("mp4", "m4v", "mov", "webm", "mkv", "avi", "3gp", "m3u8")
        private val audioExtensions = setOf("mp3", "wav", "m4a", "aac", "ogg", "flac", "opus", "amr")
        private val archiveExtensions = setOf("zip", "7z", "rar", "tar", "gz", "xz", "bz2", "zst")
        private val codeExtensions = setOf("kt", "kts", "java", "py", "js", "ts", "html", "css", "xml", "json", "yaml", "yml", "sh", "c", "h", "cpp", "rs", "go", "php", "sql")
        private val documentExtensions = setOf("pdf", "doc", "docx", "odt", "rtf", "txt", "md")
        private val spreadsheetExtensions = setOf("xls", "xlsx", "csv", "ods")
        private val presentationExtensions = setOf("ppt", "pptx", "odp")

        fun isHttpUrl(value: String): Boolean {
            val uri = runCatching { Uri.parse(value.trim()) }.getOrNull() ?: return false
            return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
        }

        fun extensionOf(value: String): String {
            if (value.isBlank()) return ""
            val uri = runCatching { Uri.parse(value.trim()) }.getOrNull()
            val pathName = uri?.lastPathSegment?.takeIf { it.isNotBlank() } ?: value.substringBefore('?').substringBefore('#')
            val name = pathName.substringAfterLast('/').substringAfterLast('\\')
            return name.substringAfterLast('.', "").lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }.orEmpty()
        }

        fun kindFor(extension: String, mimeType: String = ""): String {
            val ext = extension.lowercase().trimStart('.')
            val mime = mimeType.lowercase()
            return when {
                mime.startsWith("image/") || ext in imageExtensions -> "image"
                mime.startsWith("video/") || ext in videoExtensions -> "video"
                mime.startsWith("audio/") || ext in audioExtensions -> "audio"
                else -> "file"
            }
        }

        /**
         * Canonical containment check for local media opened or previewed by chat cards.
         * Canonical paths prevent a symlink inside an allowed directory from escaping its root.
         */
        fun isFileInsideRoots(file: File, roots: Collection<File>): Boolean {
            val candidate = runCatching { file.canonicalFile }.getOrNull() ?: return false
            if (!candidate.isFile) return false
            return roots.any { root ->
                val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
                if (!canonicalRoot.isDirectory) return@any false
                val prefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separator
                candidate.path.startsWith(prefix)
            }
        }

        fun mimeFor(extension: String): String = when (extension.lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "pdf" -> "application/pdf"
            "apk" -> "application/vnd.android.package-archive"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "odt" -> "application/vnd.oasis.opendocument.text"
            "rtf" -> "application/rtf"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "odp" -> "application/vnd.oasis.opendocument.presentation"
            "csv" -> "text/csv"
            "txt" -> "text/plain"
            "md" -> "text/markdown"
            "zip" -> "application/zip"
            "7z" -> "application/x-7z-compressed"
            "rar" -> "application/vnd.rar"
            "tar" -> "application/x-tar"
            "gz" -> "application/gzip"
            "epub" -> "application/epub+zip"
            "json" -> "application/json"
            "xml" -> "application/xml"
            else -> "application/octet-stream"
        }

        fun remote(
            title: String,
            description: String,
            url: String,
            previewUrl: String = "",
            sourceUrl: String = "",
            source: String = "",
            mimeType: String = "",
            searchUrl: String = ""
        ): RichResult? {
            val page = url.trim()
            val media = sourceUrl.trim()
            val preview = previewUrl.trim()
            if (!isHttpUrl(page) && !isHttpUrl(media)) return null
            val extension = extensionOf(media.ifBlank { page })
            val kind = kindFor(extension, mimeType)
            return RichResult(
                kind = kind,
                title = title.cleanLabel().ifBlank { "Untitled result" },
                description = description.cleanLabel(360),
                url = page.ifBlank { media },
                previewUrl = preview.takeIf { isHttpUrl(it) }.orEmpty(),
                sourceUrl = media.takeIf { isHttpUrl(it) }.orEmpty(),
                source = source.cleanLabel(90),
                mimeType = mimeType.ifBlank { mimeFor(extension) },
                extension = extension,
                searchUrl = searchUrl.takeIf { isHttpUrl(it) }.orEmpty()
            )
        }

        fun localFile(file: File, description: String = "Saved locally in Oreshnik"): RichResult? {
            if (!file.isFile || !file.exists()) return null
            val ext = file.extension.lowercase()
            val mime = mimeFor(ext)
            return RichResult(
                kind = kindFor(ext, mime),
                title = file.name.cleanLabel().ifBlank { "File" },
                description = description.cleanLabel(220),
                mimeType = mime,
                extension = ext,
                localPath = file.absolutePath,
                sizeBytes = file.length()
            )
        }

        fun installedApp(packageName: String, title: String, description: String = ""): RichResult =
            RichResult(
                kind = "app",
                title = title.cleanLabel().ifBlank { packageName },
                description = description.cleanLabel(240),
                packageName = packageName,
                mimeType = "application/vnd.android.package-archive",
                extension = "apk"
            )

        private fun String.cleanLabel(limit: Int = 360): String =
            replace(Regex("[\\u0000-\\u001F]"), " ").replace(Regex("\\s+"), " ").trim().take(limit)
    }
}
