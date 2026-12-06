package com.cndrih.oreshnik.tools

/** Output bounds shared by the Gradle runner and its regression tests. */
internal object WorkspaceBuildOutputPolicy {
    const val MAX_LOG_BYTES = 12L * 1024L * 1024L
    const val LOG_READ_CHUNK_BYTES = 32 * 1024

    fun exceedsOutputLimit(fileBytes: Long): Boolean = fileBytes > MAX_LOG_BYTES

    fun nextChunkByteCount(availableBytes: Long): Int =
        availableBytes.coerceAtLeast(0L).coerceAtMost(LOG_READ_CHUNK_BYTES.toLong()).toInt()

    fun tailStart(fileBytes: Long, maxChars: Int): Long =
        (fileBytes - maxChars.coerceAtLeast(0).toLong() * 4L).coerceAtLeast(0L)
}
