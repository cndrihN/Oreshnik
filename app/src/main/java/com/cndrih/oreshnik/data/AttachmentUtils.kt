package com.cndrih.oreshnik.data

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** Helpers for chat attachments: copy into private storage, thumbnails, and OpenAI-compatible vision payloads. */
object AttachmentUtils {
    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "rst", "adoc", "csv", "tsv", "json", "jsonl", "ndjson", "ipynb",
        "xml", "html", "htm", "xhtml", "svg", "kt", "kts", "java", "py", "pyi", "js", "mjs", "cjs", "ts", "tsx", "jsx",
        "css", "scss", "sass", "less", "yml", "yaml", "log", "sql", "sh", "bash", "zsh", "fish", "ps1", "gradle",
        "ini", "toml", "c", "cc", "cpp", "h", "hpp", "cs", "rs", "go", "php", "rb", "swift", "lua", "r", "dart",
        "scala", "groovy", "properties", "conf", "cfg", "env", "bat", "cmd", "diff", "patch", "proto", "graphql",
        "gql", "vue", "svelte", "tf", "hcl", "tfvars", "dockerfile", "makefile", "mk", "cmake", "tex", "bib", "pem"
    )
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif")
    private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "3gp", "webm", "mkv", "avi")

    // Audio extraction remains bounded by duration and output bytes; allow any accepted attachment up to 500 MiB.
    private const val MAX_MEDIA_PROCESS_BYTES = 500L * 1024L * 1024L


    fun dir(context: Context): File = File(context.filesDir, "attachments").apply { mkdirs() }

    fun maxFileBytes(context: Context): Long =
        com.cndrih.oreshnik.data.AgentPreferences(context).maxChatAttachmentSizeMb * 1024L * 1024L

    fun newFile(context: Context, ext: String): File {
        // A provider-supplied display name may contain separators or control characters.
        // Keep only a short extension token so it can never alter the private attachment path.
        val safeExtension = ext.lowercase().filter { it.isLetterOrDigit() }.take(8).ifBlank { "bin" }
        return File(
            dir(context),
            "${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$safeExtension"
        )
    }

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
        val extension = name.substringAfterLast('.', "").lowercase()
        val kind = when {
            mime.startsWith("image/") || extension in IMAGE_EXTENSIONS -> "image"
            mime.startsWith("video/") || extension in VIDEO_EXTENSIONS -> "video"
            mime.startsWith("audio/") || extension in AUDIO_EXTENSIONS -> "audio"
            else -> "file"
        }
        val maxBytes = maxFileBytes(context)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent("Attachment", "copyFromUri", "START",
            "kind=$kind extension=${extension.take(12)} mime=${mime.take(80)}")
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
                        require(total <= maxBytes) {
                            "File exceeds the current ${com.cndrih.oreshnik.data.AgentPreferences(context).maxChatAttachmentSizeMb} MB chat attachment limit."
                        }
                        output.write(buffer, 0, read)
                    }
                    total
                }
            }
        }.onFailure {
            AppFileLogger.warn("Attachment", "Picked file copy failed (kind=$kind, mime=${mime.take(80)}, error=${it.javaClass.simpleName}).")
        }.getOrNull()
        if (copied == null || !dest.exists() || dest.length() == 0L || dest.length() > maxBytes) {
            dest.delete()
            AppFileLogger.functionEvent("Attachment", "copyFromUri", "FAILED",
                "kind=$kind extension=${extension.take(12)} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            return null
        }
        return try {
            finish(dest, kind, name).also {
                AppFileLogger.functionEvent("Attachment", "copyFromUri", "SUCCESS",
                    "kind=$kind extension=${extension.take(12)} sizeBytes=${dest.length()} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            }
        } catch (error: Exception) {
            dest.delete()
            AppFileLogger.functionEvent("Attachment", "copyFromUri", "FAILED",
                "kind=$kind extension=${extension.take(12)} errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            throw error
        }
    }

    /** Wrap a file already written to app storage (e.g. by the camera app). */
    fun fromFile(context: Context, file: File, kind: String, name: String): Attachment? {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val maxBytes = maxFileBytes(context)
        AppFileLogger.functionEvent("Attachment", "fromFile", "START",
            "kind=$kind extension=${name.substringAfterLast('.', "").lowercase().take(12)} sizeBytes=${file.length()} maxBytes=$maxBytes")
        if (!file.exists() || file.length() == 0L || file.length() > maxBytes) {
            AppFileLogger.functionEvent("Attachment", "fromFile", "FAILED", "kind=$kind reason=missing_empty_or_over_limit")
            return null
        }
        return try {
            finish(file, kind, name).also {
                AppFileLogger.functionEvent("Attachment", "fromFile", "SUCCESS",
                    "kind=$kind sizeBytes=${file.length()} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            }
        } catch (error: Exception) {
            AppFileLogger.functionEvent("Attachment", "fromFile", "FAILED",
                "kind=$kind errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            throw error
        }
    }

    private fun finish(file: File, kind: String, name: String): Attachment {
        val thumb = if (kind == "video") makeVideoThumb(file) else ""
        val metadata = readMetadata(file.absolutePath, kind)
        return Attachment(file.absolutePath, kind, name, thumb, metadata = metadata)
    }

    /**
     * Read descriptive metadata at attachment time. GPS coordinates and device serial numbers are
     * deliberately excluded; extracted values are stored as untrusted file metadata, not instructions.
     */
    fun readMetadata(path: String, kind: String): String {
        val file = File(path)
        if (!file.isFile || kind !in setOf("image", "video", "audio")) return ""
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val extension = file.extension.lowercase().take(12)
        AppFileLogger.functionEvent("AttachmentMetadata", "readMetadata", "START",
            "kind=$kind extension=$extension sizeBytes=${file.length()}")
        return try {
            val entries = when (kind) {
                "image" -> imageMetadata(file)
                "video" -> videoMetadata(file)
                "audio" -> audioMetadata(file)
                else -> emptyList()
            }
            val output = buildString {
                appendLine("Media type: $kind")
                appendLine("File format: ${extension.ifBlank { "unknown" }}")
                appendLine("File size: ${file.length()} bytes")
                entries.filter { it.second.isNotBlank() }.forEach { (label, value) ->
                    appendLine("$label: ${value.replace(Regex("[\\r\\n\\u0000-\\u001f]+"), " ").trim().take(240)}")
                }
            }.trim()
            AppFileLogger.functionEvent("AttachmentMetadata", "readMetadata", "SUCCESS",
                "kind=$kind extension=$extension fields=${entries.count { it.second.isNotBlank() }} chars=${output.length} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            output
        } catch (error: Exception) {
            AppFileLogger.warn("AttachmentMetadata", "Metadata extraction failed (kind=$kind extension=$extension type=${error.javaClass.simpleName}).")
            AppFileLogger.functionEvent("AttachmentMetadata", "readMetadata", "FAILED",
                "kind=$kind extension=$extension errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            ""
        }
    }

    private fun imageMetadata(file: File): List<Pair<String, String>> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val exif = runCatching { ExifInterface(file.absolutePath) }.getOrNull()
        val orientation = exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        val orientationLabel = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> "90°"
            ExifInterface.ORIENTATION_ROTATE_180 -> "180°"
            ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> "270°"
            ExifInterface.ORIENTATION_NORMAL -> "Normal"
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> "Flipped horizontally"
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> "Flipped vertically"
            else -> "Unspecified"
        }
        return listOf(
            "Dimensions" to if (bounds.outWidth > 0 && bounds.outHeight > 0) "${bounds.outWidth} × ${bounds.outHeight}" else "",
            "Camera make" to exif?.getAttribute(ExifInterface.TAG_MAKE).orEmpty(),
            "Camera model" to exif?.getAttribute(ExifInterface.TAG_MODEL).orEmpty(),
            "Captured" to (exif?.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                ?: exif?.getAttribute(ExifInterface.TAG_DATETIME)).orEmpty(),
            "Orientation" to orientationLabel,
            "Exposure time" to exif?.getAttribute(ExifInterface.TAG_EXPOSURE_TIME).orEmpty(),
            "F-number" to exif?.getAttribute(ExifInterface.TAG_F_NUMBER).orEmpty(),
            "ISO" to exif?.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS).orEmpty(),
            "Focal length" to exif?.getAttribute(ExifInterface.TAG_FOCAL_LENGTH).orEmpty(),
            "Software" to exif?.getAttribute(ExifInterface.TAG_SOFTWARE).orEmpty()
        )
    }

    private fun videoMetadata(file: File): List<Pair<String, String>> {
        val values = mutableListOf<Pair<String, String>>()
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            fun meta(key: Int) = retriever.extractMetadata(key).orEmpty()
            values += "Container MIME" to meta(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
            values += "Duration" to formatDuration(meta(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull())
            val width = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            values += "Resolution" to if (width.isNotBlank() && height.isNotBlank()) "$width × $height" else ""
            values += "Rotation" to meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).takeIf { it.isNotBlank() }?.plus("°").orEmpty()
            values += "Overall bitrate" to meta(MediaMetadataRetriever.METADATA_KEY_BITRATE).takeIf { it.isNotBlank() }?.plus(" bit/s").orEmpty()
            values += "Capture frame rate" to meta(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE).takeIf { it.isNotBlank() }?.plus(" fps").orEmpty()
            values += "Recording date" to meta(MediaMetadataRetriever.METADATA_KEY_DATE)
        } finally {
            runCatching { retriever.release() }
        }
        values += runCatching { extractorTrackMetadata(file, includeVideo = true, includeAudio = true) }
            .onFailure { AppFileLogger.warn("AttachmentMetadata", "Video track metadata was unavailable (type=${it.javaClass.simpleName}).") }
            .getOrDefault(emptyList())
        return values
    }

    private fun audioMetadata(file: File): List<Pair<String, String>> {
        val retriever = MediaMetadataRetriever()
        val values = mutableListOf<Pair<String, String>>()
        try {
            retriever.setDataSource(file.absolutePath)
            fun meta(key: Int) = retriever.extractMetadata(key).orEmpty()
            values += "Title" to meta(MediaMetadataRetriever.METADATA_KEY_TITLE)
            values += "Artist" to meta(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            values += "Album" to meta(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            values += "Album artist" to meta(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
            values += "Genre" to meta(MediaMetadataRetriever.METADATA_KEY_GENRE)
            values += "Year" to meta(MediaMetadataRetriever.METADATA_KEY_YEAR)
            values += "Track" to meta(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
            values += "Duration" to formatDuration(meta(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull())
            values += "MIME" to meta(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
            values += "Bitrate" to meta(MediaMetadataRetriever.METADATA_KEY_BITRATE).takeIf { it.isNotBlank() }?.plus(" bit/s").orEmpty()
        } finally {
            runCatching { retriever.release() }
        }
        values += runCatching { extractorTrackMetadata(file, includeVideo = false, includeAudio = true) }
            .onFailure { AppFileLogger.warn("AttachmentMetadata", "Audio track metadata was unavailable (type=${it.javaClass.simpleName}).") }
            .getOrDefault(emptyList())
        return values
    }

    private fun extractorTrackMetadata(
        file: File,
        includeVideo: Boolean,
        includeAudio: Boolean
    ): List<Pair<String, String>> {
        val values = mutableListOf<Pair<String, String>>()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (index in 0 until extractor.trackCount.coerceAtMost(16)) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                val video = mime.startsWith("video/")
                val audio = mime.startsWith("audio/")
                if ((!video || !includeVideo) && (!audio || !includeAudio)) continue
                val prefix = if (video) "Video track" else "Audio track"
                values += "$prefix codec" to codecLabel(mime)
                if (format.containsKey(MediaFormat.KEY_BIT_RATE))
                    values += "$prefix bitrate" to "${format.getInteger(MediaFormat.KEY_BIT_RATE)} bit/s"
                if (video && format.containsKey(MediaFormat.KEY_FRAME_RATE))
                    values += "Video frame rate" to "${format.getInteger(MediaFormat.KEY_FRAME_RATE)} fps"
                if (audio && format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                    values += "Audio sample rate" to "${format.getInteger(MediaFormat.KEY_SAMPLE_RATE)} Hz"
                if (audio && format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                    values += "Audio channels" to format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).toString()
            }
        } finally {
            runCatching { extractor.release() }
        }
        return values
    }

    private fun codecLabel(mime: String): String = when (mime.lowercase()) {
        "video/avc" -> "H.264 / AVC"
        "video/hevc" -> "H.265 / HEVC"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/av01" -> "AV1"
        "video/mp4v-es" -> "MPEG-4 Visual"
        "audio/mp4a-latm" -> "AAC"
        "audio/mpeg" -> "MP3"
        "audio/opus" -> "Opus"
        "audio/flac" -> "FLAC"
        "audio/vorbis" -> "Vorbis"
        "audio/3gpp" -> "AMR-NB"
        "audio/amr-wb" -> "AMR-WB"
        "audio/raw" -> "PCM"
        else -> mime.ifBlank { "Unknown" }
    }

    private fun formatDuration(ms: Long?): String {
        if (ms == null || ms < 0L) return ""
        val totalSeconds = ms / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) "%d:%02d:%02d".format(hours, minutes, seconds)
            else "%d:%02d".format(minutes, seconds)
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

    /** First decoded video frame for an immediate non-black preview while VideoView prepares playback. */
    fun videoPreviewBitmap(path: String, maxSide: Int = 1280): Bitmap? {
        val retriever = MediaMetadataRetriever()
        var frame: Bitmap? = null
        return try {
            retriever.setDataSource(path)
            frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: return null
            val result = scale(frame, maxSide)
            if (result !== frame) frame.recycle()
            frame = null
            result
        } catch (error: Exception) {
            AppFileLogger.warn("Attachment", "Video preview frame decode failed (${error.javaClass.simpleName}).")
            null
        } finally {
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
        AppFileLogger.functionEvent("Attachment", "decodeSampled", "START", "pathPresent=" + path.isNotBlank() + " maxSide=" + maxSide)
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
        AppFileLogger.functionEvent("Attachment", "imageDataUrl", "START", "pathPresent=" + path.isNotBlank() + " maxSide=" + maxSide)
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
     * Samples evenly spaced frames only inside the user-selected interval. These are transient model-analysis
     * payloads, not user attachments, so the Settings per-message file count never applies to video frames.
     * Frame bitmaps are recycled immediately after JPEG encoding; no frame or Base64 cache file is stored.
     */
    fun videoFrameDataUrls(
        path: String,
        count: Int = 8,
        maxSide: Int = 768,
        startMs: Long = 0L,
        endMs: Long = -1L,
        context: Context? = null
    ): List<String> {
        AppFileLogger.functionEvent(
            "MediaAnalysis", "videoFrameDataUrls", "START",
            "count=" + count + " startMs=" + startMs + " endMs=" + endMs
        )
        val retriever = MediaMetadataRetriever()
        val frames = linkedSetOf<String>()
        val nativeFrames = try {
            retriever.setDataSource(path)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durationMs <= 0L) {
                emptyList()
            } else {
                val start = startMs.coerceIn(0L, durationMs)
                val requestedEnd = if (endMs < 0L) durationMs else endMs
                val end = requestedEnd.coerceIn(start, durationMs)
                if (end <= start) emptyList() else {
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
                }
            }
        } catch (error: Exception) {
            AppFileLogger.warn("Attachment", "Video keyframe sampling failed (${error.javaClass.simpleName}).")
            frames.toList()
        } finally {
            runCatching { retriever.release() }
        }
        if (nativeFrames.isNotEmpty()) return nativeFrames
        val fallback = context?.let {
            FfmpegMediaProcessor.extractVideoFrames(it, path, count, maxSide, startMs, endMs)
        }.orEmpty()
        AppFileLogger.functionEvent(
            "MediaAnalysis", "videoFrameFallback",
            if (fallback.isEmpty()) "EMPTY" else "SUCCESS",
            "source=ffmpeg frames=${fallback.size} count=$count"
        )
        return fallback
    }

    /** Text contents of a small text-like file, or null if it is not readable as text. */
    private val AUDIO_EXTENSIONS = setOf("wav", "mp3", "m4a", "aac", "ogg", "flac", "opus", "amr")

    /**
     * Encode WAV/MP3 directly. Other common audio containers/codecs are decoded through Android MediaCodec
     * and normalized to bounded mono 16 kHz WAV so OpenAI-compatible audio models can still consume them.
     */
    fun audioPayload(path: String, context: Context? = null): Pair<String, String>? {
        val extension = path.substringAfterLast('.', "").lowercase()
        AppFileLogger.functionEvent("MediaAnalysis", "audioPayload", "START", "extension=$extension")
        val file = File(path)
        if (extension !in AUDIO_EXTENSIONS || !file.isFile || file.length() == 0L || file.length() > MAX_MEDIA_PROCESS_BYTES) {
            AppFileLogger.warn("Attachment", "Audio file is missing, empty, unsupported or exceeds the 500 MB media-processing ceiling.")
            return null
        }
        if (extension == "wav" || extension == "mp3") {
            if (file.length() <= 20L * 1024L * 1024L) {
                return runCatching {
                    android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP) to extension
                }.onFailure {
                    AppFileLogger.warn("Attachment", "Audio payload encoding failed (${it.javaClass.simpleName}).")
                }.getOrNull()
            }
        }
        // MediaExtractor/MediaCodec handles the formats supported by the handset's installed codecs.
        // The decoder enforces a two-minute duration and 20 MB WAV output ceiling.
        return videoAudioPayload(path, context = context).also { result ->
            if (result == null) AppFileLogger.warn("Attachment", "Android could not decode this audio container/codec; try WAV or MP3.")
        }
    }

    /**
     * Produce a short WAV sample for capability probing. The full selected audio remains untouched
     * for the actual transcription; only the first few seconds are sent to candidate models.
     */
    fun audioProbePayload(base64: String, format: String, maxDurationMs: Long = 5_000L): Pair<String, String> {
        if (format != "wav" || base64.isBlank()) return base64 to format
        return runCatching {
            val source = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
            if (source.size < 44 ||
                String(source, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(source, 8, 4, Charsets.US_ASCII) != "WAVE") return base64 to format

            val input = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN)
            var offset = 12
            var formatTag = 0
            var sampleRate = 0
            var blockAlign = 0
            var dataOffset = -1
            var dataSizeOffset = -1
            var dataSize = 0
            while (offset + 8 <= source.size) {
                val chunkName = String(source, offset, 4, Charsets.US_ASCII)
                val chunkSize = input.getInt(offset + 4).coerceAtLeast(0)
                val chunkData = offset + 8
                if (chunkData.toLong() + chunkSize > source.size) break
                when (chunkName) {
                    "fmt " -> if (chunkSize >= 16) {
                        formatTag = input.getShort(chunkData).toInt() and 0xffff
                        sampleRate = input.getInt(chunkData + 4)
                        blockAlign = input.getShort(chunkData + 12).toInt() and 0xffff
                    }
                    "data" -> {
                        dataOffset = chunkData
                        dataSizeOffset = offset + 4
                        dataSize = chunkSize
                        break
                    }
                }
                offset = chunkData + chunkSize + (chunkSize and 1)
            }
            // Keep uncommon/compressed WAV formats intact rather than cutting at an unsafe byte boundary.
            if (formatTag !in setOf(1, 3) || sampleRate <= 0 || blockAlign <= 0 ||
                dataOffset < 0 || dataSizeOffset < 0 || dataSize <= 0) return base64 to format

            val maxBytes = (sampleRate.toLong() * blockAlign * maxDurationMs.coerceAtLeast(250L) / 1000L)
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val trimmedDataSize = minOf(dataSize, maxBytes - (maxBytes % blockAlign))
            if (trimmedDataSize <= 0 || trimmedDataSize >= dataSize) return base64 to format

            val result = ByteArray(dataOffset + trimmedDataSize)
            source.copyInto(result, endIndex = dataOffset + trimmedDataSize)
            val output = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
            output.putInt(4, result.size - 8)
            output.putInt(dataSizeOffset, trimmedDataSize)
            android.util.Base64.encodeToString(result, android.util.Base64.NO_WRAP) to "wav"
        }.getOrElse {
            AppFileLogger.warn("Attachment", "Audio probe sample could not be trimmed; using the original clip (${it.javaClass.simpleName}).")
            base64 to format
        }
    }

    /**
     * Extracts the audio track from the selected video interval, decodes it with Android MediaCodec,
     * downmixes to mono 16-bit PCM, resamples to 16 kHz and returns a WAV payload for audio-capable models.
     * The operation is bounded to two minutes and 20 MB so a long recording cannot exhaust app memory.
     */

    /**
     * Extracts audio from a video track, decodes it with Android MediaCodec, downmixes it to mono
     * 16-bit PCM, resamples to 16 kHz and returns a WAV payload. Every audio track is attempted:
     * a broken/unsupported secondary stream must not hide a usable primary soundtrack.
     */
    fun videoAudioPayload(
        path: String,
        startMs: Long = 0L,
        endMs: Long = -1L,
        context: Context? = null
    ): Pair<String, String>? {
        AppFileLogger.functionEvent("MediaAnalysis", "videoAudioPayload", "START", "startMs=" + startMs + " endMs=" + endMs)
        if (path.isBlank() || !File(path).isFile) {
            AppFileLogger.warn("MediaAnalysis", "videoAudioPayload received a blank or missing video file.")
            return null
        }

        val scanner = MediaExtractor()
        val audioTracks = try {
            scanner.setDataSource(path)
            (0 until scanner.trackCount).mapNotNull { index ->
                runCatching {
                    val mime = scanner.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/", ignoreCase = true)) index to mime else null
                }.getOrNull()
            }
        } catch (error: Exception) {
            AppFileLogger.warn("Attachment", "Video audio-track discovery failed (${error.javaClass.simpleName}); trying FFmpeg if available.")
            emptyList()
        } finally {
            runCatching { scanner.release() }
        }

        val nativePayload = if (audioTracks.isEmpty()) {
            AppFileLogger.warn("Attachment", "Android MediaExtractor found no readable audio track; trying FFmpeg if available.")
            null
        } else {
            val containerDurationUs = videoDurationMs(path).takeIf { it > 0L }?.let { it * 1_000L } ?: -1L
            var decoded: Pair<String, String>? = null
            for ((trackIndex, mime) in audioTracks) {
                val decoders = audioDecoderCandidates(mime)
                for (decoderName in decoders) {
                    try {
                        val payload = decodeVideoAudioTrack(
                            path = path,
                            trackIndex = trackIndex,
                            startMs = startMs,
                            endMs = endMs,
                            containerDurationUs = containerDurationUs,
                            decoderName = decoderName
                        )
                        if (payload != null) {
                            AppFileLogger.info("Attachment", "Decoded video audio track $trackIndex ($mime) using ${decoderName ?: "platform-default"}; tried ${decoders.size} decoder candidate(s).")
                            decoded = payload
                            break
                        }
                        AppFileLogger.warn(
                            "MediaAnalysis",
                            "Audio track $trackIndex ($mime) produced no PCM using decoder ${decoderName ?: "platform-default"}; trying the next installed decoder."
                        )
                    } catch (error: Exception) {
                        AppFileLogger.warn(
                            "MediaAnalysis",
                            "Audio track $trackIndex ($mime) failed with decoder ${decoderName ?: "platform-default"} (${error.javaClass.simpleName}); trying the next installed decoder."
                        )
                    }
                }
                if (decoded != null) break
            }
            if (decoded == null) AppFileLogger.warn("Attachment", "All ${audioTracks.size} video audio track(s) failed to produce PCM; trying FFmpeg if available.")
            decoded
        }
        if (nativePayload != null) return nativePayload

        val fallback = context?.let {
            FfmpegMediaProcessor.extractAudioWav(it, path, startMs, endMs)
        }
        AppFileLogger.functionEvent(
            "MediaAnalysis", "videoAudioFallback",
            if (fallback == null) "EMPTY" else "SUCCESS",
            "source=ffmpeg available=${context != null}"
        )
        return fallback
    }

    /**
     * Enumerate codecs for the selected audio MIME type. The device's preferred decoder is tried first,
     * followed by alternate installed decoders so one broken hardware codec does not discard the soundtrack.
     */
    private fun audioDecoderCandidates(mime: String): List<String?> {
        val candidates = runCatching {
            val format = MediaFormat().apply { setString(MediaFormat.KEY_MIME, mime) }
            val preferred = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            val installed = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { info -> !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
                .map { it.name }
                .distinct()
            fun isSoftware(name: String): Boolean =
                name.contains("google", true) ||
                    name.contains("software", true) ||
                    name.contains("ffmpeg", true) ||
                    name.startsWith("c2.android.", true)
            val software = installed.filter(::isSoftware).sorted()
            val nonSoftware = installed.filterNot(::isSoftware).sorted()
            // Always reserve one of the three bounded attempts for an Android software decoder
            // where available; an OEM hardware decoder can be the source of an empty-PCM failure.
            buildList {
                preferred?.let(::add)
                nonSoftware.firstOrNull { it != preferred }?.let(::add)
                software.firstOrNull { it != preferred }?.let(::add)
                nonSoftware.firstOrNull { it != preferred && it !in this }?.let(::add)
            }.distinct().take(3)
        }.getOrDefault(emptyList())
        return if (candidates.isEmpty()) listOf(null) else candidates
    }

    /** Decodes one selected audio stream with a fresh extractor/codec for every fallback attempt. */
    private fun decodeVideoAudioTrack(
        path: String,
        trackIndex: Int,
        startMs: Long,
        endMs: Long,
        containerDurationUs: Long,
        decoderName: String?
    ): Pair<String, String>? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(path)
            if (trackIndex !in 0 until extractor.trackCount) return null
            val sourceFormat = extractor.getTrackFormat(trackIndex)
            val mime = sourceFormat.getString(MediaFormat.KEY_MIME)
                ?.takeIf { it.startsWith("audio/", ignoreCase = true) } ?: return null
            val trackDurationUs = if (sourceFormat.containsKey(MediaFormat.KEY_DURATION)) {
                runCatching { sourceFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(-1L).coerceAtLeast(0L)
            } else -1L

            val startUs = startMs.coerceAtLeast(0L) * 1_000L
            val knownEnds = listOf(trackDurationUs, containerDurationUs).filter { it > 0L }
            val mediaEndUs = knownEnds.minOrNull() ?: Long.MAX_VALUE
            val requestedEndUs = if (endMs < 0L) mediaEndUs else endMs.coerceAtLeast(startMs) * 1_000L
            val endUs = minOf(requestedEndUs, mediaEndUs, startUs + MAX_VIDEO_AUDIO_DURATION_US)
            if (endUs <= startUs) return null

            val sourceRate = sourceFormat.integerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 48_000).coerceAtLeast(8_000)
            val sourceChannels = sourceFormat.integerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 1).coerceIn(1, 8)
            extractor.selectTrack(trackIndex)
            // At zero, starting at the extractor's initial sample avoids a needless seek on providers
            // whose MP4/WebM indexes or edit lists do not implement an exact zero-time seek correctly.
            if (startUs > 0L) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            decoder = if (decoderName.isNullOrBlank()) {
                MediaCodec.createDecoderByType(mime)
            } else {
                MediaCodec.createByCodecName(decoderName)
            }
            decoder.configure(sourceFormat, null, null, 0)
            decoder.start()

            val decodedMono = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo()
            var inputFinished = false
            var outputFinished = false
            var outputRate = sourceRate
            var outputChannels = sourceChannels
            var outputEncoding = AudioFormat.ENCODING_PCM_16BIT
            var inputSamplesQueued = 0
            var outputBuffersReceived = 0
            var outputBytesReceived = 0L
            var lastOutputPresentationTimeUs = -1L
            val deadline = System.nanoTime() + 45_000_000_000L

            while (!outputFinished &&
                decodedMono.size() < MAX_DECODED_MONO_BYTES &&
                System.nanoTime() < deadline
            ) {
                if (!inputFinished) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                            ?: throw IllegalStateException("Audio decoder returned no input buffer.")
                        inputBuffer.clear()
                        val sampleTrackIndex = extractor.sampleTrackIndex
                        val sampleTimeUs = extractor.sampleTime
                        if (sampleTrackIndex < 0 || sampleTimeUs < 0L || sampleTimeUs > endUs) {
                            decoder.queueInputBuffer(
                                inputIndex, 0, 0, maxOf(0L, sampleTimeUs),
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputFinished = true
                        } else {
                            val sampleFlags = extractor.sampleFlags
                            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                                throw IllegalStateException("Encrypted audio samples require DRM keys and cannot be decoded as clear audio.")
                            }
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inputIndex, 0, 0, maxOf(0L, sampleTimeUs),
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputFinished = true
                            } else {
                                // MediaExtractor marks fragmented access units explicitly. Forward the
                                // corresponding MediaCodec flag; dropping it can make otherwise valid
                                // compressed frames fail to decode.
                                var codecFlags = 0
                                if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                                    codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                                }
                                decoder.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, codecFlags)
                                inputSamplesQueued++
                                extractor.advance()
                            }
                        }
                    }
                }

                when (val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000L)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val decodedFormat = decoder.outputFormat
                        outputRate = decodedFormat.integerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sourceRate).coerceAtLeast(8_000)
                        outputChannels = decodedFormat.integerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, sourceChannels).coerceIn(1, 8)
                        outputEncoding = decodedFormat.integerOrDefault(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER,
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    else -> if (outputIndex >= 0) {
                        try {
                            val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (bufferInfo.size > 0 && !isCodecConfig &&
                                bufferInfo.presentationTimeUs >= startUs &&
                                bufferInfo.presentationTimeUs <= endUs
                            ) {
                                val outputBuffer = decoder.getOutputBuffer(outputIndex)
                                    ?: throw IllegalStateException("Audio decoder returned no output buffer.")
                                outputBuffersReceived++
                                outputBytesReceived += bufferInfo.size.toLong()
                                lastOutputPresentationTimeUs = bufferInfo.presentationTimeUs
                                appendMonoPcm16(
                                    decodedMono, outputBuffer, bufferInfo.offset, bufferInfo.size,
                                    outputChannels, outputEncoding
                                )
                            }
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputFinished = true
                            }
                        } finally {
                            decoder.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            if (decodedMono.size() == 0) {
                AppFileLogger.warn(
                    "MediaAnalysis",
                    "Audio decoder emitted no PCM: codec=${decoder?.name ?: decoderName ?: "unknown"} mime=$mime " +
                        "inputSamples=$inputSamplesQueued outputBuffers=$outputBuffersReceived outputBytes=$outputBytesReceived " +
                        "sourceRate=$sourceRate sourceChannels=$sourceChannels outputRate=$outputRate " +
                        "outputChannels=$outputChannels pcmEncoding=$outputEncoding lastPtsUs=$lastOutputPresentationTimeUs " +
                        "inputFinished=$inputFinished outputFinished=$outputFinished"
                )
                return null
            }
            AppFileLogger.info(
                "MediaAnalysis",
                "Audio decoder produced PCM: codec=${decoder?.name ?: decoderName ?: "unknown"} mime=$mime " +
                    "inputSamples=$inputSamplesQueued outputBuffers=$outputBuffersReceived outputBytes=$outputBytesReceived " +
                    "pcmBytes=${decodedMono.size()} outputRate=$outputRate outputChannels=$outputChannels"
            )
            val pcm16At16k = resampleMonoPcm16(decodedMono.toByteArray(), outputRate, TARGET_AUDIO_SAMPLE_RATE)
            if (pcm16At16k.isEmpty()) return null
            val wav = makeWav(pcm16At16k, TARGET_AUDIO_SAMPLE_RATE, 1)
            if (wav.size > MAX_AUDIO_PAYLOAD_BYTES) {
                AppFileLogger.warn("Attachment", "Extracted video audio exceeded the audio payload limit.")
                return null
            }
            return android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP) to "wav"
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun MediaFormat.integerOrDefault(key: String, fallback: Int): Int =
        runCatching { getInteger(key) }.getOrDefault(fallback)

    private fun appendMonoPcm16(
        output: ByteArrayOutputStream,
        source: ByteBuffer,
        offset: Int,
        size: Int,
        channels: Int,
        encoding: Int
    ) {
        val buffer = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val validStart = offset.coerceIn(0, source.limit())
        val validEnd = (offset.toLong() + size.toLong())
            .coerceIn(validStart.toLong(), source.limit().toLong()).toInt()
        if (validEnd <= validStart) return
        buffer.position(validStart)
        buffer.limit(validEnd)
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }
        val frameBytes = bytesPerSample * channels
        val frames = buffer.remaining() / frameBytes
        for (frame in 0 until frames) {
            var sum = 0.0
            repeat(channels) {
                val sample = when (encoding) {
                    AudioFormat.ENCODING_PCM_FLOAT -> (buffer.float.coerceIn(-1f, 1f) * 32767f).toInt()
                    AudioFormat.ENCODING_PCM_32BIT -> (buffer.int shr 16)
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                        val b0 = buffer.get().toInt() and 0xff
                        val b1 = buffer.get().toInt() and 0xff
                        val b2 = buffer.get().toInt()
                        (((b2 shl 24) or (b1 shl 16) or (b0 shl 8)) shr 16)
                    }
                    AudioFormat.ENCODING_PCM_8BIT -> (((buffer.get().toInt() and 0xff) - 128) shl 8)
                    else -> buffer.short.toInt()
                }
                sum += sample.coerceIn(-32768, 32767)
            }
            val mono = (sum / channels).toInt().coerceIn(-32768, 32767)
            output.write(mono and 0xff)
            output.write((mono shr 8) and 0xff)
        }
    }

    private fun resampleMonoPcm16(source: ByteArray, sourceRate: Int, targetRate: Int): ByteArray {
        if (source.size < 2 || sourceRate <= 0 || targetRate <= 0) return ByteArray(0)
        if (sourceRate == targetRate) return source
        val samples = ShortArray(source.size / 2)
        val input = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN)
        for (i in samples.indices) samples[i] = input.short
        val targetCount = (samples.size.toLong() * targetRate / sourceRate)
            .coerceIn(1L, MAX_TARGET_AUDIO_SAMPLES.toLong()).toInt()
        val result = ByteBuffer.allocate(targetCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until targetCount) {
            val position = i.toDouble() * sourceRate / targetRate
            val left = position.toInt().coerceIn(0, samples.lastIndex)
            val right = (left + 1).coerceAtMost(samples.lastIndex)
            val fraction = position - left
            val value = samples[left] * (1.0 - fraction) + samples[right] * fraction
            result.putShort(value.toInt().coerceIn(-32768, 32767).toShort())
        }
        return result.array()
    }

    private fun makeWav(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1.toShort())
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(sampleRate * channels * 2)
        header.putShort((channels * 2).toShort())
        header.putShort(16.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        return header.array() + pcm
    }

    private const val TARGET_AUDIO_SAMPLE_RATE = 16_000
    private const val MAX_VIDEO_AUDIO_DURATION_US = 120_000_000L
    private const val MAX_DECODED_MONO_BYTES = 12 * 1024 * 1024
    private const val MAX_TARGET_AUDIO_SAMPLES = TARGET_AUDIO_SAMPLE_RATE * 120
    private const val MAX_AUDIO_PAYLOAD_BYTES = 20 * 1024 * 1024

    fun readText(path: String, name: String, maxChars: Int = 60_000): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in TEXT_EXTENSIONS || maxChars <= 0) return null
        return runCatching {
            val file = File(path)
            require(file.isFile) { "attachment file is missing" }
            val byteLimit = (maxChars.toLong() * 4L + 8L).coerceAtMost(file.length()).coerceAtMost(2L * 1024L * 1024L).toInt()
            val bytes = file.inputStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var remaining = byteLimit
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    remaining -= count
                }
                output.toByteArray()
            }
            val text = when {
                bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() ->
                    bytes.copyOfRange(2, bytes.size).toString(Charsets.UTF_16LE)
                bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() ->
                    bytes.copyOfRange(2, bytes.size).toString(Charsets.UTF_16BE)
                bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte() ->
                    bytes.copyOfRange(3, bytes.size).toString(Charsets.UTF_8)
                bytes.any { it == 0.toByte() } -> throw IllegalArgumentException("binary data is not a text/code file")
                else -> bytes.toString(Charsets.UTF_8)
            }
            if (text.length > maxChars || file.length() > bytes.size) {
                text.take(maxChars) + "\n[truncated]"
            } else text.take(maxChars)
        }.onFailure {
            AppFileLogger.warn("Attachment", "Text attachment read failed (${it.javaClass.simpleName}).")
        }.getOrNull()
    }
}
