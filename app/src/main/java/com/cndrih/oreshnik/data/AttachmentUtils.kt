package com.cndrih.oreshnik.data

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** Helpers for chat attachments: copy into private storage, thumbnails, and OpenAI-compatible vision payloads. */
object AttachmentUtils {
    private const val MAX_FILE_BYTES = 40L * 1024 * 1024
    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "csv", "tsv", "json", "xml", "html", "htm", "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx",
        "css", "yml", "yaml", "log", "sql", "sh", "gradle", "ini", "toml", "c", "cpp", "h", "hpp", "rs", "go", "php",
        "rb", "swift", "properties", "conf", "env", "bat"
    )

    fun dir(context: Context): File = File(context.filesDir, "attachments").apply { mkdirs() }

    fun newFile(context: Context, ext: String): File =
        File(dir(context), "${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.${ext.ifBlank { "bin" }}")

    private fun displayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0).orEmpty().ifBlank { "file" }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    /** Copy a picked document into app storage. Returns null if it cannot be read or is too large. */
    fun copyFromUri(context: Context, uri: Uri): Attachment? {
        val name = displayName(context, uri)
        val mime = context.contentResolver.getType(uri).orEmpty()
        val kind = when {
            mime.startsWith("image/") -> "image"
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS -> "audio"
            else -> "file"
        }
        val dest = newFile(context, name.substringAfterLast('.', "").take(8))
        val copied = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_FILE_BYTES) { "File exceeds the 40 MB chat attachment limit." }
                        output.write(buffer, 0, read)
                    }
                    total
                }
            }
        }.onFailure {
            AppFileLogger.warn("Attachment", "Picked file copy failed (kind=$kind, mime=${mime.take(80)}, error=${it.javaClass.simpleName}).")
        }.getOrNull()
        if (copied == null || !dest.exists() || dest.length() == 0L || dest.length() > MAX_FILE_BYTES) {
            dest.delete()
            return null
        }
        return finish(dest, kind, name)
    }

    /** Wrap a file already written to app storage (e.g. by the camera app). */
    fun fromFile(file: File, kind: String, name: String): Attachment? {
        if (!file.exists() || file.length() == 0L || file.length() > MAX_FILE_BYTES) return null
        return finish(file, kind, name)
    }

    private fun finish(file: File, kind: String, name: String): Attachment {
        val thumb = if (kind == "video") makeVideoThumb(file) else ""
        return Attachment(file.absolutePath, kind, name, thumb)
    }

    private fun makeVideoThumb(file: File): String {
        val retriever = MediaMetadataRetriever()
        var frame: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            retriever.setDataSource(file.absolutePath)
            frame = retriever.getFrameAtTime(500_000, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: retriever.getFrameAtTime(0) ?: return ""
            val output = scale(frame!!, 480)
            if (output !== frame) scaled = output
            val thumb = File(file.absolutePath + ".thumb.jpg")
            thumb.outputStream().use { output.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            thumb.absolutePath
        } catch (error: Exception) {
            AppFileLogger.warn("Attachment", "Video thumbnail generation failed (${error.javaClass.simpleName}).")
            ""
        } finally {
            scaled?.recycle()
            frame?.recycle()
            runCatching { retriever.release() }
        }
    }

    private fun scale(src: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxSide) return src
        val ratio = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(src, (src.width * ratio).toInt().coerceAtLeast(1), (src.height * ratio).toInt().coerceAtLeast(1), true)
    }

    /** Decode an image with sub-sampling and EXIF rotation applied. */
    fun decodeSampled(path: String, maxSide: Int): Bitmap? {
        if (path.isBlank()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            val bitmap = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val degrees = when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (degrees == 0f) bitmap
            else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
                .also { rotated -> if (rotated !== bitmap) bitmap.recycle() }
        }.onFailure {
            AppFileLogger.warn("Attachment", "Image decode/EXIF processing failed (${it.javaClass.simpleName}).")
        }.getOrNull()
    }

    private fun toDataUrl(bitmap: Bitmap, quality: Int): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** data: URL for an OpenAI-style {"type":"image_url"} content part. */
    fun imageDataUrl(path: String, maxSide: Int = 1280): String? {
        val decoded = decodeSampled(path, maxSide) ?: return null
        var scaled: Bitmap? = null
        try {
            val output = scale(decoded, maxSide)
            if (output !== decoded) scaled = output
            return toDataUrl(output, 82)
        } finally {
            scaled?.recycle()
            decoded.recycle()
        }
    }

    /** Reads video duration in milliseconds without retaining decoder resources. */
    fun videoDurationMs(path: String): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        } catch (error: Exception) {
            AppFileLogger.warn("Attachment", "Video duration lookup failed (${error.javaClass.simpleName}).")
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Samples evenly spaced frames only inside the user-selected interval. Frame bitmaps are recycled
     * immediately after JPEG encoding; no frame or Base64 cache file is created on disk.
     */
    fun videoFrameDataUrls(
        path: String,
        count: Int = 8,
        maxSide: Int = 768,
        startMs: Long = 0L,
        endMs: Long = -1L
    ): List<String> {
        val retriever = MediaMetadataRetriever()
        val frames = linkedSetOf<String>()
        return try {
            retriever.setDataSource(path)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durationMs <= 0L) return emptyList()
            val start = startMs.coerceIn(0L, durationMs)
            val requestedEnd = if (endMs < 0L) durationMs else endMs
            val end = requestedEnd.coerceIn(start, durationMs)
            if (end <= start) return emptyList()
            val sampleCount = count.coerceIn(2, 12)
            for (i in 0 until sampleCount) {
                val timeMs = start + ((end - start) * i) / (sampleCount - 1)
                val timeUs = timeMs * 1000L
                var frame: Bitmap? = null
                var scaled: Bitmap? = null
                try {
                    frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                    val output = scale(frame, maxSide)
                    if (output !== frame) scaled = output
                    frames.add(toDataUrl(output, 75))
                } finally {
                    scaled?.recycle()
                    frame?.recycle()
                }
            }
            frames.toList()
        } catch (error: Exception) {
            AppFileLogger.warn("Attachment", "Video keyframe sampling failed (${error.javaClass.simpleName}).")
            frames.toList()
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Text contents of a small text-like file, or null if it is not readable as text. */
    private val AUDIO_EXTENSIONS = setOf("wav", "mp3", "m4a", "aac", "ogg", "flac", "opus", "amr")

    /** Base64 audio plus the `format` value OpenAI-style `input_audio` parts expect. Only wav and mp3 are universally accepted. */
    fun audioPayload(path: String): Pair<String, String>? {
        val file = File(path)
        val format = when (path.substringAfterLast('.', "").lowercase()) { "wav" -> "wav"; "mp3" -> "mp3"; else -> return null }
        if (!file.exists() || file.length() == 0L || file.length() > 20L * 1024 * 1024) return null
        return runCatching {
            android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP) to format
        }.onFailure {
            AppFileLogger.warn("Attachment", "Audio payload encoding failed (${it.javaClass.simpleName}).")
        }.getOrNull()
    }

    fun readText(path: String, name: String, maxChars: Int = 60_000): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in TEXT_EXTENSIONS) return null
        return runCatching {
            val text = File(path).bufferedReader(Charsets.UTF_8).use { r ->
                val buf = CharArray(maxChars + 1)
                val n = r.read(buf)
                if (n <= 0) "" else String(buf, 0, n)
            }
            if (text.length > maxChars) text.take(maxChars) + "\n[truncated]" else text
        }.onFailure {
            AppFileLogger.warn("Attachment", "Text attachment read failed (${it.javaClass.simpleName}).")
        }.getOrNull()
    }
}
