package com.cndrih.oreshnik.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import com.cndrih.oreshnik.tools.WorkspaceProcessTreeTerminator
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Safe, bounded local-media operations backed by Ubuntu's FFmpeg/FFprobe packages.
 *
 * Inputs are staged in a short-lived private workspace folder which is the only user-data
 * path bound into PRoot for this operation. Commands use argument arrays, no shell, local
 * file protocols only, bounded input/output and process-tree cancellation.
 */
internal object FfmpegCommandBuilder {
    fun audioExtractionArguments(inputPath: String, outputPath: String, startMs: Long, durationMs: Long): List<String> =
        listOf("-hide_banner", "-nostdin", "-loglevel", "error", "-y",
            "-protocol_whitelist", "file,pipe,data", "-ss", seconds(startMs), "-i", inputPath,
            "-t", seconds(durationMs), "-map", "0:a:0", "-vn", "-sn", "-dn",
            "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "-f", "wav", outputPath)

    fun frameExtractionArguments(
        inputPath: String, outputPattern: String, startMs: Long, durationMs: Long, count: Int, maxSide: Int
    ): List<String> {
        val safeCount = count.coerceIn(1, MAX_VIDEO_FRAMES)
        val intervalMs = if (safeCount <= 1) durationMs else (durationMs / (safeCount - 1)).coerceAtLeast(250L)
        val fps = String.format(Locale.US, "%.6f", 1000.0 / intervalMs)
        val side = maxSide.coerceIn(128, 1280)
        return listOf("-hide_banner", "-nostdin", "-loglevel", "error", "-y",
            "-protocol_whitelist", "file,pipe,data", "-ss", seconds(startMs), "-i", inputPath,
            "-t", seconds(durationMs), "-map", "0:v:0", "-an", "-sn", "-dn",
            "-vf", "fps=$fps,scale=$side:$side:force_original_aspect_ratio=decrease:force_divisible_by=2",
            "-frames:v", safeCount.toString(), "-q:v", "4", outputPattern)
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
    private const val MAX_LOG_BYTES = 2L * 1024L * 1024L

    fun extractAudioWav(context: Context, inputPath: String, startMs: Long = 0L, endMs: Long = -1L): Pair<String, String>? {
        val app = context.applicationContext
        val input = File(inputPath)
        if (!input.isFile || input.length() !in 1..MAX_INPUT_BYTES) {
            AppFileLogger.warn("Ffmpeg", "Audio fallback skipped: input is missing, empty or over 500 MB.")
            return null
        }
        val start = startMs.coerceAtLeast(0L)
        val requestedDuration = if (endMs < 0L) MAX_AUDIO_DURATION_MS else (endMs - start).coerceAtLeast(0L)
        val duration = requestedDuration.coerceAtMost(MAX_AUDIO_DURATION_MS)
        if (duration <= 0L) return null

        val workspace = createMediaWorkspace(app) ?: return null
        val stagedInput = stageInput(input, workspace) ?: run { workspace.deleteRecursively(); return null }
        val output = File(workspace, "audio.wav")
        val log = File(workspace, "ffmpeg-audio.log")
        val started = android.os.SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent("Ffmpeg", "extractAudioWav", "START",
            "extension=${input.extension.lowercase().take(12)} startMs=$start durationMs=$duration sizeBytes=${input.length()}")
        return try {
            run(app, "ffmpeg", workspace,
                FfmpegCommandBuilder.audioExtractionArguments(stagedInput.name, output.name, start, duration),
                log, COMMAND_TIMEOUT_SECONDS)
            require(output.isFile && output.length() in 45..MAX_AUDIO_OUTPUT_BYTES) {
                "Ubuntu FFmpeg did not produce a bounded WAV audio track."
            }
            val bytes = output.readBytes()
            require(bytes.size >= 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") {
                "Ubuntu FFmpeg output is not a valid RIFF/WAVE file."
            }
            AppFileLogger.functionEvent("Ffmpeg", "extractAudioWav", "SUCCESS",
                "outputBytes=${bytes.size} durationMs=${android.os.SystemClock.elapsedRealtime() - started}")
            Base64.encodeToString(bytes, Base64.NO_WRAP) to "wav"
        } catch (error: Exception) {
            AppFileLogger.warn("Ffmpeg", "Ubuntu FFmpeg audio fallback failed (${error.javaClass.simpleName}): ${error.message.orEmpty().take(220)}")
            AppFileLogger.functionEvent("Ffmpeg", "extractAudioWav", "FAILED",
                "errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - started}")
            null
        } finally {
            workspace.deleteRecursively()
        }
    }

    fun probeDurationMs(context: Context, inputPath: String): Long? {
        val app = context.applicationContext
        val input = File(inputPath)
        if (!input.isFile || input.length() !in 1..MAX_INPUT_BYTES) return null
        val workspace = createMediaWorkspace(app) ?: return null
        val stagedInput = stageInput(input, workspace) ?: run { workspace.deleteRecursively(); return null }
        val log = File(workspace, "ffprobe.log")
        return try {
            val output = run(app, "ffprobe", workspace,
                listOf("-v", "error", "-protocol_whitelist", "file,pipe,data",
                    "-show_entries", "format=duration", "-of", "default=noprint_wrappers=1:nokey=1",
                    stagedInput.name), log, 15L)
            output.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.times(1000.0)?.toLong()
        } catch (error: Exception) {
            AppFileLogger.warn("Ffmpeg", "Ubuntu FFprobe duration inspection failed (${error.javaClass.simpleName}).")
            null
        } finally {
            workspace.deleteRecursively()
        }
    }

    fun extractVideoFrames(
        context: Context, inputPath: String, count: Int = 8, maxSide: Int = 768,
        startMs: Long = 0L, endMs: Long = -1L
    ): List<String> {
        val app = context.applicationContext
        val input = File(inputPath)
        if (!input.isFile || input.length() !in 1..MAX_INPUT_BYTES) {
            AppFileLogger.warn("Ffmpeg", "Frame fallback skipped: input is missing, empty or over 500 MB.")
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

        val workspace = createMediaWorkspace(app) ?: return emptyList()
        val stagedInput = stageInput(input, workspace) ?: run { workspace.deleteRecursively(); return emptyList() }
        val frameCount = count.coerceIn(1, MAX_VIDEO_FRAMES)
        val directory = File(workspace, "frames").apply { mkdirs() }
        val outputPattern = "frames/frame-%03d.jpg"
        val log = File(workspace, "ffmpeg-frames.log")
        val started = android.os.SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent("Ffmpeg", "extractVideoFrames", "START",
            "frameLimit=$frameCount maxSide=${maxSide.coerceIn(128, 1280)} startMs=$start durationMs=$duration")
        return try {
            run(app, "ffmpeg", workspace,
                FfmpegCommandBuilder.frameExtractionArguments(stagedInput.name, outputPattern, start, duration, frameCount, maxSide),
                log, COMMAND_TIMEOUT_SECONDS)
            val files = directory.listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith("frame-") && it.extension.equals("jpg", true) }
                .sortedBy { it.name }.take(frameCount)
            val frames = files.mapNotNull { file ->
                var bitmap: Bitmap? = null
                try {
                    val decoded = BitmapFactory.decodeFile(file.absolutePath) ?: return@mapNotNull null
                    bitmap = decoded
                    val output = ByteArrayOutputStream()
                    if (!decoded.compress(Bitmap.CompressFormat.JPEG, 78, output)) return@mapNotNull null
                    "data:image/jpeg;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                } catch (error: Exception) {
                    AppFileLogger.warn("Ffmpeg", "Frame bitmap encoding failed (${error.javaClass.simpleName}).")
                    null
                } finally {
                    bitmap?.recycle()
                }
            }
            AppFileLogger.functionEvent("Ffmpeg", "extractVideoFrames", if (frames.isEmpty()) "EMPTY" else "SUCCESS",
                "frames=${frames.size} durationMs=${android.os.SystemClock.elapsedRealtime() - started}")
            frames
        } catch (error: Exception) {
            AppFileLogger.warn("Ffmpeg", "Ubuntu FFmpeg frame fallback failed (${error.javaClass.simpleName}): ${error.message.orEmpty().take(220)}")
            AppFileLogger.functionEvent("Ffmpeg", "extractVideoFrames", "FAILED",
                "errorType=${error.javaClass.simpleName} durationMs=${android.os.SystemClock.elapsedRealtime() - started}")
            emptyList()
        } finally {
            workspace.deleteRecursively()
        }
    }

    private fun createMediaWorkspace(context: Context): File? = runCatching {
        val root = WorkspaceFolderAccess(context).root.canonicalFile
        val directory = File(root, ".oreshnik-media/${UUID.randomUUID()}").canonicalFile
        require(directory.path.startsWith(root.path + File.separator)) {
            "Media workspace path escaped the Oreshnik workspace."
        }
        check(directory.mkdirs()) { "Unable to create the Ubuntu media workspace." }
        val ubuntu = UbuntuRuntimeManager(context)
        check(ubuntu.isInstalled()) { "Ubuntu Linux runtime is not ready; FFmpeg/FFprobe are provided by Ubuntu." }
        check(ubuntu.isCommandAvailable("ffmpeg") && ubuntu.isCommandAvailable("ffprobe")) {
            "Ubuntu FFmpeg/FFprobe packages are missing. Update Ubuntu runtime packages in Settings."
        }
        directory
    }.onFailure {
        AppFileLogger.warn("Ffmpeg", "Ubuntu media workspace is unavailable: ${it.message.orEmpty().take(180)}")
    }.getOrNull()

    private fun stageInput(input: File, destination: File): File? = runCatching {
        val extension = input.extension.takeIf { it.matches(Regex("[A-Za-z0-9]{1,10}")) } ?: "bin"
        val target = File(destination, "input.$extension")
        input.copyTo(target, overwrite = true)
        require(target.isFile && target.length() == input.length()) {
            "Media input staging failed integrity verification."
        }
        target
    }.onFailure {
        AppFileLogger.warn("Ffmpeg", "Could not stage local media input into Ubuntu workspace: ${it.message.orEmpty().take(180)}")
    }.getOrNull()

    private fun run(
        context: Context, command: String, workingDirectory: File, arguments: List<String>, log: File, timeoutSeconds: Long
    ): String {
        val ubuntu = UbuntuRuntimeManager(context)
        require(ubuntu.isInstalled() && ubuntu.isCommandAvailable(command)) {
            "Ubuntu $command is missing. Update Ubuntu runtime packages in Settings."
        }
        val commandArguments = ubuntu.commandArguments(command, arguments, workingDirectory)
        var process: Process? = null
        try {
            val builder = ProcessBuilder(listOf(ubuntu.prootExecutable().absolutePath) + commandArguments)
                .directory(workingDirectory)
                .redirectErrorStream(true)
                .redirectOutput(log)
            ubuntu.configureProot(builder)
            process = builder.start()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                WorkspaceProcessTreeTerminator.terminate(process)
                throw IllegalStateException("Ubuntu $command exceeded its ${timeoutSeconds}s processing limit.")
            }
            require(!log.isFile || log.length() <= MAX_LOG_BYTES) {
                "Ubuntu $command exceeded its bounded diagnostic output limit."
            }
            val output = log.takeIf { it.isFile }?.readText()?.take(8_000).orEmpty()
            require(process.exitValue() == 0) {
                "Ubuntu $command exited with code ${process.exitValue()}: ${output.take(1_000)}"
            }
            return output
        } finally {
            process?.let { running ->
                if (running.isAlive) WorkspaceProcessTreeTerminator.terminate(running)
            }
        }
    }
}
