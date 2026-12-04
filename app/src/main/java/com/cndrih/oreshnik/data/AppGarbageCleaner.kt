package com.cndrih.oreshnik.data

import android.content.Context
import android.os.SystemClock
import com.cndrih.oreshnik.AppFileLogger
import java.io.File
import java.nio.file.Files

data class SafeGarbageFile(
    val absolutePath: String,
    val relativePath: String,
    val bytes: Long,
    val modifiedAt: Long
)

data class GarbageScan(
    val files: List<SafeGarbageFile>,
    val totalBytes: Long,
    val cutoffTime: Long
)

/**
 * Conservative cache cleaner. It never traverses user attachments, conversations, artifacts,
 * skills, project workspaces, bundled runtimes, databases, preferences or APK files.
 */
class AppGarbageCleaner(context: Context) {
    private val app = context.applicationContext

    fun scan(): GarbageScan {
        val startedAt = SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent("AiGarbageCleaner", "scan", "START", "retentionHours=" + DEFAULT_RETENTION_HOURS)
        // Retention is intentionally fixed at exactly 24 hours; callers cannot extend or shorten it.
        val cutoff = System.currentTimeMillis() - DEFAULT_RETENTION_HOURS * 60L * 60L * 1000L
        val roots = listOf(app.cacheDir, app.codeCacheDir).distinctBy { it.canonicalPath }
        val files = mutableListOf<SafeGarbageFile>()
        roots.forEach { root ->
            if (!root.isDirectory) return@forEach
            collect(root.canonicalFile, root.canonicalFile, cutoff, files)
        }
        val unique = files.distinctBy { it.absolutePath }
        val totalBytes = unique.sumOf { it.bytes }
        AppFileLogger.functionEvent(
            "AiGarbageCleaner", "scan", "SUCCESS",
            "eligibleFiles=" + unique.size + " eligibleBytes=" + totalBytes +
                " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
        )
        return GarbageScan(unique, totalBytes, cutoff)
    }

    fun delete(scan: GarbageScan): Pair<Int, Long> {
        val startedAt = SystemClock.elapsedRealtime()
        AppFileLogger.functionEvent(
            "AiGarbageCleaner", "delete", "START",
            "candidateCount=" + scan.files.size + " candidateBytes=" + scan.totalBytes +
                " retentionHours=" + DEFAULT_RETENTION_HOURS
        )
        var deleted = 0
        var bytes = 0L
        val allowedRoots = listOf(app.cacheDir, app.codeCacheDir).mapNotNull {
            runCatching { it.canonicalFile }.getOrNull()
        }
        // Enforce the 24-hour boundary again at deletion time; a stale or fabricated scan cannot
        // broaden the retention window between inventory and user confirmation.
        val strictCutoff = minOf(
            scan.cutoffTime,
            System.currentTimeMillis() - DEFAULT_RETENTION_HOURS * 60L * 60L * 1000L
        )
        scan.files.forEach { candidate ->
            runCatching {
                val file = File(candidate.absolutePath)
                val canonical = file.canonicalFile
                val root = allowedRoots.firstOrNull { canonical.path.startsWith(it.path + File.separator) } ?: return@runCatching
                if (!canonical.isFile || Files.isSymbolicLink(file.toPath())) return@runCatching
                if (canonical.lastModified() > strictCutoff) return@runCatching
                val size = canonical.length()
                if (canonical.delete()) {
                    deleted++
                    bytes += size
                }
            }
        }
        allowedRoots.forEach(::removeEmptyDirectories)
        AppFileLogger.functionEvent(
            "AiGarbageCleaner", "delete", "SUCCESS",
            "candidateCount=" + scan.files.size + " deleted=" + deleted + " deletedBytes=" + bytes +
                " durationMs=" + (SystemClock.elapsedRealtime() - startedAt)
        )
        return deleted to bytes
    }

    private fun collect(root: File, directory: File, cutoff: Long, output: MutableList<SafeGarbageFile>) {
        val entries = directory.listFiles().orEmpty()
        for (entry in entries) {
            val canonical = runCatching { entry.canonicalFile }.getOrNull() ?: continue
            if (!canonical.path.startsWith(root.path + File.separator)) continue
            if (runCatching { Files.isSymbolicLink(entry.toPath()) }.getOrDefault(true)) continue
            if (entry.isDirectory) {
                // Never remove runtime-install staging while an install is in progress.
                if (entry.name.startsWith("runtime-assets-") &&
                    app.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
                        .getString("runtime_install_state", "").orEmpty() == "running") continue
                collect(root, entry, cutoff, output)
            } else if (entry.isFile && entry.lastModified() in 1..cutoff) {
                output += SafeGarbageFile(
                    absolutePath = canonical.absolutePath,
                    relativePath = canonical.relativeTo(root).invariantSeparatorsPath,
                    bytes = entry.length(),
                    modifiedAt = entry.lastModified()
                )
            }
        }
    }

    private fun removeEmptyDirectories(root: File) {
        if (!root.isDirectory) return
        root.walkBottomUp().filter { it != root && it.isDirectory }.forEach { directory ->
            if (directory.listFiles().isNullOrEmpty()) directory.delete()
        }
    }

    companion object {
        const val DEFAULT_RETENTION_HOURS = 24L
    }
}
