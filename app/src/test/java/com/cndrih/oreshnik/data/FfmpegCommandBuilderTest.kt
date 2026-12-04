package com.cndrih.oreshnik.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FfmpegCommandBuilderTest {
    @Test
    fun buildsBoundedAudioExtractionAsArgumentArray() {
        val args = FfmpegCommandBuilder.audioExtractionArguments(
            inputPath = "/data/user/0/app/files/clip with spaces.mp4",
            outputPath = "/data/user/0/app/cache/clip.wav",
            startMs = 1_500,
            durationMs = 45_000
        )

        assertTrue(args.contains("/data/user/0/app/files/clip with spaces.mp4"))
        assertTrue(args.contains("/data/user/0/app/cache/clip.wav"))
        assertTrue(args.containsAll(listOf("-map", "0:a:0", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "-f", "wav")))
        assertFalse(args.any { it.contains("&&") || it.contains(";") || it.contains("|") })
        assertTrue(args[args.indexOf("-ss") + 1] == "1.500")
        assertTrue(args[args.indexOf("-t") + 1] == "45.000")
    }

    @Test
    fun buildsFrameExtractionWithBoundedCountAndScale() {
        val args = FfmpegCommandBuilder.frameExtractionArguments(
            inputPath = "/private/clip.mp4",
            outputPattern = "/private/cache/frame-%03d.jpg",
            startMs = 2_000,
            durationMs = 8_000,
            count = 50,
            maxSide = 2_000
        )

        assertTrue(args.containsAll(listOf("-map", "0:v:0", "-frames:v", "12", "-q:v", "4")))
        assertTrue(args.any { it.startsWith("fps=") && it.contains("scale=1280:1280") })
        assertTrue(args.contains("/private/clip.mp4"))
        assertFalse(args.any { it.startsWith("http://") || it.startsWith("https://") })
    }
}
