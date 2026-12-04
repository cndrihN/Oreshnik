package com.cndrih.oreshnik.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.util.Locale

/**
 * Lightweight local image analysis for attachment verification.
 *
 * The SHA-256 digest is computed by ChatAttachmentTool. This helper adds decoded dimensions
 * and a 64-bit difference hash (dHash), which can help compare resized/recompressed copies.
 * It does not identify people and does not establish authorship or authenticity on its own.
 */
internal object ImageFingerprint {
    fun analyze(file: File): String {
        if (!file.isFile || file.length() <= 0L) return "Image file is missing or empty."
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return "The file signature is image-like, but Android could not decode its pixel dimensions."

        var sampleSize = 1
        // Reduce even extremely large source dimensions to a bounded decode size before allocating pixels.
        while (width / sampleSize > 512 || height / sampleSize > 512) {
            if (sampleSize >= (1 shl 22)) break
            sampleSize *= 2
        }
        val sampled = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
        ) ?: return "Dimensions: ${width} × ${height}; pixel decoding failed."
        var grid: Bitmap? = null
        return try {
            grid = Bitmap.createScaledBitmap(sampled, 9, 8, true)
            fun luminance(x: Int, y: Int): Int {
                val pixel = grid!!.getPixel(x, y)
                val red = (pixel shr 16) and 0xff
                val green = (pixel shr 8) and 0xff
                val blue = pixel and 0xff
                return (299 * red + 587 * green + 114 * blue) / 1000
            }
            var hash = 0L
            var bit = 63
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    if (luminance(x, y) > luminance(x + 1, y)) {
                        hash = hash or (1L shl bit)
                    }
                    bit--
                }
            }
            "Decoded dimensions: ${width} × ${height}\nPerceptual dHash-64: ${String.format(Locale.US, "%016x", hash)}\nSampling scale: 1/${sampleSize}"
        } catch (error: Exception) {
            "Dimensions: ${width} × ${height}; perceptual hash unavailable (${error.javaClass.simpleName})."
        } finally {
            if (grid !== sampled) grid?.recycle()
            sampled.recycle()
        }
    }
}
