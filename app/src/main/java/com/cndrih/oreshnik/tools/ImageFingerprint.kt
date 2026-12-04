package com.cndrih.oreshnik.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.cndrih.oreshnik.AppFileLogger
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Bounded local image analysis for image provenance and near-duplicate verification.
 *
 * SHA-256 detects byte-identical files. dHash, rotation-tolerant pHash and a compact RGB
 * histogram provide independent signals for resized, recompressed or rotated copies. These
 * signals are similarity evidence only; they do not establish identity, authorship or authenticity.
 */
internal object ImageFingerprint {
    private const val HASH_SIDE = 32
    private const val MAX_DECODE_SIDE = 512
    private const val MAX_SHA_COMPARE_BYTES = 100L * 1024L * 1024L

    private data class Fingerprint(
        val width: Int,
        val height: Int,
        val dHash: Long,
        val pHashes: List<Long>,
        val rgbHistogram: IntArray,
        val meanBrightness: Double,
        val contrast: Double
    )

    fun analyze(file: File): String {
        val startedAt = SystemClock.elapsedRealtime()
        val sizeBytes = if (file.isFile) file.length() else 0L
        AppFileLogger.functionEvent("ImageFingerprint", "analyze", "START", "sizeBytes=" + sizeBytes)
        return try {
            val output = analyzeUnlogged(file)
            AppFileLogger.functionEvent(
                "ImageFingerprint", "analyze", "SUCCESS",
                "sizeBytes=" + sizeBytes + " outputChars=" + output.length +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            output
        } catch (error: Exception) {
            AppFileLogger.warn("ImageFingerprint", "Image analysis failed type=" + error.javaClass.simpleName)
            AppFileLogger.functionEvent(
                "ImageFingerprint", "analyze", "FAILED",
                "sizeBytes=" + sizeBytes + " errorType=" + error.javaClass.simpleName +
                    " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            throw error
        }
    }

    private fun analyzeUnlogged(file: File): String {
        val fp = fingerprint(file) ?: return if (!file.isFile || file.length() <= 0L) {
            "Image file is missing or empty."
        } else {
            "Image dimensions or pixels could not be decoded safely."
        }
        return buildString {
            appendLine("Decoded dimensions: ${fp.width} × ${fp.height}")
            appendLine("Perceptual dHash-64: ${hex(fp.dHash)}")
            appendLine("Perceptual pHash-64: ${hex(fp.pHashes.first())}")
            appendLine("Rotation variants: 0°, 90°, 180°, 270° (used for candidate comparison)")
            appendLine("RGB histogram (12 bins): ${fp.rgbHistogram.joinToString("") { "%02x".format(Locale.US, it) }}")
            appendLine("Mean brightness: ${"%.3f".format(Locale.US, fp.meanBrightness)}")
            append("Luminance contrast: ${"%.3f".format(Locale.US, fp.contrast)}")
        }
    }

    fun compare(original: File, candidate: File): String {
        val startedAt = SystemClock.elapsedRealtime()
        val originalBytes = if (original.isFile) original.length() else 0L
        val candidateBytes = if (candidate.isFile) candidate.length() else 0L
        AppFileLogger.functionEvent(
            "ImageFingerprint", "compare", "START",
            "originalBytes=" + originalBytes + " candidateBytes=" + candidateBytes
        )
        return try {
            val output = compareUnlogged(original, candidate)
            AppFileLogger.functionEvent(
                "ImageFingerprint", "compare", "SUCCESS",
                "originalBytes=" + originalBytes + " candidateBytes=" + candidateBytes +
                    " outputChars=" + output.length + " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            output
        } catch (error: Exception) {
            AppFileLogger.warn("ImageFingerprint", "Image comparison failed type=" + error.javaClass.simpleName)
            AppFileLogger.functionEvent(
                "ImageFingerprint", "compare", "FAILED",
                "errorType=" + error.javaClass.simpleName + " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
            )
            throw error
        }
    }

    private fun compareUnlogged(original: File, candidate: File): String {
        val left = fingerprint(original) ?: return "The attached image could not be decoded for comparison."
        val right = fingerprint(candidate) ?: return "The candidate image could not be decoded for comparison."
        val dDistance = java.lang.Long.bitCount(left.dHash xor right.dHash)
        val pDistance = left.pHashes.minOf { a ->
            right.pHashes.minOf { b -> java.lang.Long.bitCount(a xor b) }
        }
        var histogramDistance = 0
        for (i in left.rgbHistogram.indices) histogramDistance += abs(left.rgbHistogram[i] - right.rgbHistogram[i])
        val colorSimilarity = (100.0 * (1.0 - histogramDistance / 1530.0)).coerceIn(0.0, 100.0)
        val exactBytes = if (original.length() <= MAX_SHA_COMPARE_BYTES &&
            candidate.length() <= MAX_SHA_COMPARE_BYTES) sha256(original) == sha256(candidate) else null
        val verdict = when {
            exactBytes == true -> "Exact byte-for-byte match (SHA-256)"
            pDistance <= 5 && dDistance <= 8 && colorSimilarity >= 94.0 -> "Very strong near-duplicate signal"
            pDistance <= 10 && (dDistance <= 14 || colorSimilarity >= 90.0) -> "Strong near-duplicate candidate"
            pDistance <= 16 && colorSimilarity >= 82.0 -> "Possible visual match; inspect crop, context and source"
            else -> "No strong near-duplicate match from these fingerprints"
        }
        return buildString {
            appendLine("Local image comparison (the attached image was not uploaded):")
            appendLine("Attached dimensions: ${left.width} × ${left.height}")
            appendLine("Candidate dimensions: ${right.width} × ${right.height}")
            appendLine("SHA-256 exact match: ${exactBytes?.let { if (it) "yes" else "no" } ?: "not computed (file exceeds 100 MiB)"}")
            appendLine("dHash Hamming distance: $dDistance / 64 (lower is closer)")
            appendLine("Rotation-adjusted pHash Hamming distance: $pDistance / 64 (lower is closer)")
            appendLine("RGB histogram similarity: ${"%.1f".format(Locale.US, colorSimilarity)}%")
            appendLine("Assessment: $verdict")
            append("Fingerprints support duplicate/similarity checks only. They do not prove that two images depict the same real-world subject or establish source authenticity.")
        }
    }

    private fun fingerprint(file: File): Fingerprint? {
        if (!file.isFile || file.length() <= 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        var sampleSize = 1
        while (width / sampleSize > MAX_DECODE_SIDE || height / sampleSize > MAX_DECODE_SIDE) {
            if (sampleSize >= (1 shl 22)) break
            sampleSize *= 2
        }
        val sampled = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: return null
        var normalized: Bitmap? = null
        var dHashBitmap: Bitmap? = null
        return try {
            normalized = Bitmap.createScaledBitmap(sampled, HASH_SIDE, HASH_SIDE, true)
            val pixels = IntArray(HASH_SIDE * HASH_SIDE)
            normalized.getPixels(pixels, 0, HASH_SIDE, 0, 0, HASH_SIDE, HASH_SIDE)
            val lum = IntArray(pixels.size)
            var sum = 0.0
            var squareSum = 0.0
            val counts = IntArray(12)
            pixels.forEachIndexed { index, pixel ->
                val red = (pixel ushr 16) and 0xff
                val green = (pixel ushr 8) and 0xff
                val blue = pixel and 0xff
                val value = (299 * red + 587 * green + 114 * blue) / 1000
                lum[index] = value
                sum += value
                squareSum += value.toDouble() * value
                counts[red ushr 6]++
                counts[4 + (green ushr 6)]++
                counts[8 + (blue ushr 6)]++
            }
            dHashBitmap = Bitmap.createScaledBitmap(normalized, 9, 8, true)
            val dPixels = IntArray(72)
            dHashBitmap.getPixels(dPixels, 0, 9, 0, 0, 9, 8)
            var dHash = 0L
            var bit = 63
            for (y in 0 until 8) for (x in 0 until 8) {
                if (luma(dPixels[y * 9 + x]) > luma(dPixels[y * 9 + x + 1])) dHash = dHash or (1L shl bit)
                bit--
            }
            val pHashes = (0..3).map { perceptualHash(rotate(lum, it)) }
            val pixelsCount = HASH_SIDE * HASH_SIDE
            val histogram = IntArray(12) { (counts[it] * 255.0 / pixelsCount).toInt().coerceIn(0, 255) }
            val mean = sum / pixelsCount
            val variance = (squareSum / pixelsCount - mean * mean).coerceAtLeast(0.0)
            Fingerprint(width, height, dHash, pHashes, histogram, mean / 255.0, sqrt(variance) / 255.0)
        } catch (_: Exception) {
            null
        } finally {
            if (dHashBitmap !== normalized && dHashBitmap !== sampled) dHashBitmap?.recycle()
            if (normalized !== sampled) normalized?.recycle()
            sampled.recycle()
        }
    }

    private fun rotate(values: IntArray, turns: Int): IntArray {
        if (turns == 0) return values
        val out = IntArray(values.size)
        for (y in 0 until HASH_SIDE) for (x in 0 until HASH_SIDE) {
            val target = when (turns) {
                1 -> (x * HASH_SIDE) + (HASH_SIDE - 1 - y)
                2 -> ((HASH_SIDE - 1 - y) * HASH_SIDE) + (HASH_SIDE - 1 - x)
                else -> ((HASH_SIDE - 1 - x) * HASH_SIDE) + y
            }
            out[target] = values[y * HASH_SIDE + x]
        }
        return out
    }

    /** 8×8 low-frequency DCT hash, with the DC coefficient excluded from the median threshold. */
    private fun perceptualHash(values: IntArray): Long {
        val basis = Array(8) { frequency ->
            DoubleArray(HASH_SIDE) { coordinate ->
                cos((2.0 * coordinate + 1.0) * frequency * PI / (2.0 * HASH_SIDE))
            }
        }
        val coefficients = DoubleArray(64)
        for (v in 0 until 8) for (u in 0 until 8) {
            var total = 0.0
            for (y in 0 until HASH_SIDE) {
                val vertical = basis[v][y]
                val row = y * HASH_SIDE
                for (x in 0 until HASH_SIDE) total += values[row + x] * basis[u][x] * vertical
            }
            coefficients[v * 8 + u] = total
        }
        val median = coefficients.copyOfRange(1, 64).sorted()[31]
        var hash = 0L
        for (index in 0 until 64) if (coefficients[index] > median) hash = hash or (1L shl (63 - index))
        return hash
    }

    private fun luma(pixel: Int): Int {
        val red = (pixel ushr 16) and 0xff
        val green = (pixel ushr 8) and 0xff
        val blue = pixel and 0xff
        return (299 * red + 587 * green + 114 * blue) / 1000
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }

    private fun hex(value: Long): String = String.format(Locale.US, "%016x", value)
}
