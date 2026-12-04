package com.cndrih.oreshnik.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.cndrih.oreshnik.AppFileLogger
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Safe, bounded local-media operations backed by the app-bundled FFmpeg/FFprobe executables.
 *
 * Commands are always passed as argument arrays (never through a shell), the input is an
 * app-private local file, network protocols are disabled in the FFmpeg build, and output
 * duration/size/frame counts are bounded before data is handed to a model.
 */
internal object FfmpegCommandBuilder {
    fun audioExtractionArguments(
        inputPath: String,
        outputPath: String,
        startMs: Long,
        durationMs: Long
    ): List<String> = listOf(
        "-hide_banner", "-nostdin", "-loglevel", "error", "-y",
        "-ss", seconds(startMs),
        "-i", inputPath,
        "-t", seconds(durationMs),
        "-map", "0:a:0",
        "-vn", "-sn", "-dn",
        "-ac", "1", "-ar", "16000",
        "-c:a", "pcm_s16le",
        "-f", "wav",
        outputPath
    )

    fun frameExtractionArguments(
        inputPath: String,
        outputPattern: String,
        startMs: Long,
        durationMs: Long,
        count: Int,
        maxSide: Int
    ): List<String> {
        val safeCount = count.coerceIn(1, MAX_VIDEO_FRAMES)
        val intervalMs = if (safeCount <= 1) durationMs else
            (durationMs / (safeCount - 1)).coerceAtLeast(250L)
        val fps = String.format(Locale.US, "1/%.3f", intervalMs / 1000.0)
        val side = maxSide.coerceIn(128, 1280)
        return listOf(
            "-hide_banner", "-nostdin", "-loglevel", "error", "-y",
            "-ss", seconds(startMs),
            "-i", inputPath,
            "-t", seconds(durationMs),
            "-map", "0:v:0",
            "-an", "-sn", "-dn",
            "-vf", "fps=$fps,scale=$side:$side:force_original_aspect_ratio=decrease:force_divisible_by=2",
            "-frames:v", safeCount.toString(),
            "-q:v", "4",
            outputPattern
        )
    }

    private fun seconds(milliseconds: Long): String =
        String.format(Locale.US, "%.3f", milliseconds.coerceAtLeast(0L) / 1000.0)

    private const val MAX_VIDEO_FRAMES = 12
}

internal object FfmpegMediaProcessor {
    private const val MAX_INPUT_BYTES = 500L * 1024L * 1024L
    private const val MAX_AUDIO_DURATION_MS = 120_000L
    private const val MAX_AUDIO_OUTPUT_BYTES = 20L * 1024L * 1024L
    private const val MAX_VIDEO_SAMPLE_DURATION_MS = 30L * 60L * 1_000L
    private const val COMMAND_TIMEOUT_SECONDS = 90L
    private const val MAX_VIDEO_FRAMES = 12

    private fun binary(context: Context, name: String): File =
        File(context.applicationContext.applicationInfo.nativeLibraryDir, "libexec_media_$name.so")

    fun extractAudioWav(
        context: Context,
        inputPath: String,
        startMs: Long = 0L,
        endMs: Long = -1L
    ): Pair<String, String>? {
        val contextApp = context.applicationContext
        val input = File(inputPath)
        if (!input.isFile || input.length() !in 1..MAX_INPUT_BYTES) {
            AppFileLogger.warn("Ffmpeg", "Audio fallback skipped: input is missing, empty or over 500 MB.")
            return null
        }
        val ffmpeg = binary(contextApp, "ffmpeg")
        if (!ffmpeg.isFile || !ffmpeg.canExecute()) {
            AppFileLogger.warn("Ffmpeg", "Audio fallback skipped: bundled ffmpeg is not executable.")
            return null
        }

        val start = startMs.coerceAtLeast(0L)
        val requestedDuration = if (endMs < 0L) MAX_AUDIO_DURATION_MS else
            (endMs - start).coerceAtLeast(0L)
        val duration = requestedDuration.coerceAtMost(MAX_AUDIO_DURATION_MS)
        if (duration <= 0L) return null

        val output = File(contextApp.cacheDir, "ffmpeg-audio-${UUID.randomUUID()}.wav")
        val log = File(contextApp.cacheDir, "ffmpeg-audio-${UUID.randomUUID()}.log")
        val started = android.os.SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent(
            "Ffmpeg", "extractAudioWav", "START",
            "extension=${input.extension.lowercase().take(12)} startMs=$start durationMs=$duration sizeBytes=${input.length()}"
        )
        return try {
            val args = FfmpegCommandBuilder.audioExtractionArguments(
                input.absolutePath, output.absolutePath, start, duration
            )
            run(ffmpeg, args, log, COMMAND_TIMEOUT_SECONDS)
            require(output.isFile && output.length() in 45..MAX_AUDIO_OUTPUT_BYTES) {
                "FFmpeg did not produce a bounded WAV audio track."
            }
            val bytes = output.readBytes()
            require(bytes.size >= 44 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") {
                "FFmpeg output is not a valid RIFF/WAVE file."
            }
            AppFileLogger.functionEvent(
                "Ffmpeg", "extractAudioWav", "SUCCESS",
                "outputBytes=${bytes.size} durationMs=${android.os.SystemClock.elapsedRealtime() - started}"
            )
            Base64.encodeToString(bytes, Base64.NO_WRAP) to "wav"
        } catch (error: Exception) {
            AppFileLogger.warn(
                "Ffmpeg",
                "Video audio fallback failed (${error.javaClass.simpleName}): ${error.message.orEmpty().take(220)}"
            )
            AppFileLogger.functionEvent(
                "Ffmpeg", "extractAudioWav", "FAILED",
                "errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - started}"
            )
            null
        } finally {
            output.delete()
            log.delete()
        }
    }

    /** Read container duration using FFprobe; Android metadata retriever remains a fallback. */
    fun probeDurationMs(context: Context, inputPath: String): Long? {
        val input = File(inputPath)
        val ffprobe = binary(context.applicationContext, "ffprobe")
        if (!input.isFile || !ffprobe.isFile || !ffprobe.canExecute()) return null
        val output = File(context.cacheDir, "ffprobe-duration-${UUID.randomUUID()}.txt")
        return try {
            run(
                ffprobe,
                listOf(
                    "-v", "error",
                    "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    input.absolutePath
                ),
                output,
                15L
            )
            output.readText().trim().toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.times(1000.0)
                ?.toLong()
        } catch (error: Exception) {
            AppFileLogger.warn("Ffmpeg", "FFprobe duration inspection failed (${error.javaClass.simpleName}).")
            null
        } finally {
            output.delete()
        }
    }

    fun extractVideoFrames(
        context: Context,
        inputPath: String,
        count: Int = 8,
        maxSide: Int = 768,
        startMs: Long = 0L,
        endMs: Long = -1L
    ): List<String> {
        val app = context.applicationContext
        val input = File(inputPath)
        if (!input.isFile || input.length() !in 1..MAX_INPUT_BYTES) {
            AppFileLogger.warn("Ffmpeg", "Frame fallback skipped: input is missing, empty or over 500 MB.")
            return emptyList()
        }
        val ffmpeg = binary(app, "ffmpeg")
        if (!ffmpeg.isFile || !ffmpeg.canExecute()) {
            AppFileLogger.warn("Ffmpeg", "Frame fallback skipped: bundled ffmpeg is not executable.")
            return emptyList()
        }
        val durationMs = probeDurationMs(app, input.absolutePath)
            ?: AttachmentUtils.videoDurationMs(input.absolutePath).takeIf { it > 0L }
        val start = startMs.coerceAtLeast(0L)
        val requestedEnd = when {
            endMs >= 0L -> endMs.coerceAtLeast(start)
            durationMs != null -> durationMs
            else -> start + MAX_AUDIO_DURATION_MS
        }
        val end = minOf(requestedEnd, durationMs ?: Long.MAX_VALUE, start + MAX_VIDEO_SAMPLE_DURATION_MS)
        val duration = end - start
        if (duration <= 0L) return emptyList()

        val frameCount = count.coerceIn(1, MAX_VIDEO_FRAMES)
        val directory = File(app.cacheDir, "ffmpeg-frames-${UUID.randomUUID()}").apply { mkdirs() }
        val outputPattern = File(directory, "frame-%03d.jpg").absolutePath
        val log = File(app.cacheDir, "ffmpeg-frames-${UUID.randomUUID()}.log")
        val started = android.os.SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent(
            "Ffmpeg", "extractVideoFrames", "START",
            "frameLimit=$frameCount maxSide=${maxSide.coerceIn(128, 1280)} startMs=$start durationMs=$duration"
        )
        return try {
            val args = FfmpegCommandBuilder.frameExtractionArguments(
                input.absolutePath, outputPattern, start, duration, frameCount, maxSide
            )
            run(ffmpeg, args, log, COMMAND_TIMEOUT_SECONDS)
            val files = directory.listFiles()
                .orEmpty()
                .filter { it.isFile && it.name.startsWith("frame-") && it.extension.equals("jpg", true) }
                .sortedBy { it.name }
                .take(frameCount)
            val frames = files.mapNotNull { file ->
                var bitmap: Bitmap? = null
                try {
                    val decodedBitmap = BitmapFactory.decodeFile(file.absolutePath) ?: return@mapNotNull null
                    bitmap = decodedBitmap
                    val out = ByteArrayOutputStream()
                    if (!decodedBitmap.compress(Bitmap.CompressFormat.JPEG, 78, out)) return@mapNotNull null
                    "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                } catch (error: Exception) {
                    AppFileLogger.warn("Ffmpeg", "Frame bitmap encoding failed (${error.javaClass.simpleName}).")
                    null
                } finally {
                    bitmap?.recycle()
                }
            }
            AppFileLogger.functionEvent(
                "Ffmpeg", "extractVideoFrames", if (frames.isEmpty()) "EMPTY" else "SUCCESS",
                "frames=${frames.size} durationMs=${android.os.SystemClock.elapsedRealtime() - started}"
            )
            frames
        } catch (error: Exception) {
            AppFileLogger.warn(
                "Ffmpeg",
                "Video frame fallback failed (${error.javaClass.simpleName}): ${error.message.orEmpty().take(220)}"
            )
            AppFileLogger.functionEvent(
                "Ffmpeg", "extractVideoFrames", "FAILED",
                "errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - started}"
            )
            emptyList()
        } finally {
            directory.deleteRecursively()
            log.delete()
        }
    }

    private fun run(binary: File, arguments: List<String>, log: File, timeoutSeconds: Long) {
        require(binary.isFile && binary.canExecute()) { "${binary.name} is missing or not executable." }
        var process: Process? = null
        try {
            process = ProcessBuilder(listOf(binary.absolutePath) + arguments)
                .directory(binary.parentFile?.parentFile?.parentFile)
                .redirectErrorStream(true)
                .redirectOutput(log)
                .start()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroy()
                if (process.isAlive) process.destroyForcibly()
                throw IOExceptionLikeTimeout("${binary.name} exceeded its ${timeoutSeconds}s processing limit.")
            }
            val output = log.takeIf { it.isFile }?.readText()?.take(8_000).orEmpty()
            require(process.exitValue() == 0) {
                "${binary.name} exited with code ${process.exitValue()}: ${output.take(1_000)}"
            }
        } finally {
            runCatching { process?.destroy() }
        }
    }

    private class IOExceptionLikeTimeout(message: String) : IllegalStateException(message)
}
