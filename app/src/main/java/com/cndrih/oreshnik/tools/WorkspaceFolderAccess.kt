package com.cndrih.oreshnik.tools

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.cndrih.oreshnik.AppFileLogger
import java.io.File
import java.io.IOException

/**
 * Grants persistent access to a user-selected SAF tree. Tools execute against a private
 * filesystem mirror because Android content:// documents are not POSIX files. Synchronization
 * copies project files in both directions while leaving the original .git directory untouched.
 */
class WorkspaceFolderAccess(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("workspace-folder-access", Context.MODE_PRIVATE)
    val root: File = File(app.getExternalFilesDir("workspace") ?: File(app.filesDir, "workspace"), "projects")
        .apply { mkdirs() }

    val selectedUri: Uri?
        get() = preferences.getString(KEY_URI, null)?.let(Uri::parse)

    val selectedName: String?
        get() = preferences.getString(KEY_NAME, null)

    val isExternalSelected: Boolean get() = selectedUri != null

    fun select(uri: Uri) {
        val tree = DocumentFile.fromTreeUri(app, uri) ?: error("Unable to open the selected folder")
        require(tree.isDirectory && tree.canRead() && tree.canWrite()) {
            "The selected folder must allow reading and writing"
        }
        val previous = selectedUri
        if (previous != null && previous != uri) syncToSelected()
        if (previous == null) {
            val backup = File(root.parentFile, "projects-sandbox-backup")
            if (root.exists() && !backup.exists()) root.renameTo(backup)
        } else if (previous != uri) {
            root.listFiles()?.forEach { child ->
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
        }
        root.mkdirs()
        preferences.edit().putString(KEY_URI, uri.toString()).putString(KEY_NAME, tree.name ?: "Project folder").apply()
        AppFileLogger.info("WorkspaceFolderAccess", "Linked external project folder: ${tree.name ?: "Project folder"}")
        logged("Initial folder synchronization") { syncFromSelected() }
    }

    fun clearSelection() {
        AppFileLogger.info("WorkspaceFolderAccess", "Cleared linked project folder")
        preferences.edit().remove(KEY_URI).remove(KEY_NAME).apply()
    }

    @Synchronized
    fun restoreSandbox() = logged("Restore private sandbox") {
        syncToSelected()
        root.deleteRecursively()
        val backup = File(root.parentFile, "projects-sandbox-backup")
        if (!backup.renameTo(root)) root.mkdirs()
        clearSelection()
    }

    @Synchronized
    fun syncFromSelected() = logged("Synchronize linked folder into workspace") {
        val uri = selectedUri ?: return@logged
        val tree = DocumentFile.fromTreeUri(app, uri) ?: throw IOException("Selected project folder is no longer available")
        require(tree.canRead()) { "Read access to the selected project folder was revoked" }
        root.mkdirs()
        copyTreeToMirror(tree, root)
    }

    @Synchronized
    fun deleteSelectedPath(relativePath: String) {
        val uri = selectedUri ?: return
        require(relativePath.isNotBlank() && !relativePath.startsWith("/") && !relativePath.contains('\\')) { "Use a relative project path" }
        val segments = relativePath.split('/').filter { it.isNotBlank() }
        require(segments.isNotEmpty() && segments.none { it == "." || it == ".." }) { "Invalid project path" }
        var current = DocumentFile.fromTreeUri(app, uri) ?: throw IOException("Selected project folder is unavailable")
        segments.forEachIndexed { index, segment ->
            current = current.findFile(segment) ?: return
            if (index < segments.lastIndex) require(current.isDirectory) { "Invalid project path" }
        }
        require(current.delete()) { "Unable to delete $relativePath in the selected folder" }
    }

    @Synchronized
    fun syncToSelected() = logged("Synchronize workspace into linked folder") {
        val uri = selectedUri ?: return@logged
        val tree = DocumentFile.fromTreeUri(app, uri) ?: throw IOException("Selected project folder is no longer available")
        require(tree.canWrite()) { "Write access to the selected project folder was revoked" }
        copyMirrorToTree(root, tree)
    }

    private fun copyTreeToMirror(source: DocumentFile, destination: File) {
        val children = source.listFiles()
        val sourceNames = children.mapNotNull { it.name }.toSet()
        destination.listFiles()?.filter { it.name != ".git" && it.name !in sourceNames }?.forEach { stale ->
            if (stale.isDirectory) stale.deleteRecursively() else stale.delete()
        }
        children.forEach { child ->
            val name = child.name ?: return@forEach
            if (name == ".git") return@forEach
            val target = File(destination, name)
            if (child.isDirectory) {
                if (target.exists() && !target.isDirectory) target.delete()
                if (!target.exists()) target.mkdirs()
                if (target.isDirectory) copyTreeToMirror(child, target)
            } else if (child.isFile) {
                if (target.isDirectory) target.deleteRecursively()
                val sameMetadata = target.isFile && target.length() == child.length() && child.lastModified() > 0L && target.lastModified() == child.lastModified()
                if (!sameMetadata) {
                    val input = app.contentResolver.openInputStream(child.uri) ?: return@forEach
                    target.parentFile?.mkdirs()
                    input.use { stream -> target.outputStream().use { stream.copyTo(it) } }
                    if (child.lastModified() > 0L) target.setLastModified(child.lastModified())
                }
            }
        }
    }

    private fun copyMirrorToTree(source: File, destination: DocumentFile) {
        val children = source.listFiles().orEmpty()
        val sourceNames = children.map { it.name }.toSet()
        destination.listFiles().filter { it.name != ".git" && it.name !in sourceNames }.forEach { stale ->
            require(stale.delete()) { "Unable to remove deleted workspace item: ${stale.name}" }
        }
        children.forEach { child ->
            if (child.name == ".git") return@forEach
            if (child.isDirectory) {
                val existing = destination.findFile(child.name)
                if (existing != null && !existing.isDirectory) require(existing.delete()) { "Unable to replace file with folder: ${child.name}" }
                val directory = destination.findFile(child.name)
                    ?.takeIf { it.isDirectory } ?: destination.createDirectory(child.name)
                    ?: throw IOException("Unable to create folder ${child.name}")
                copyMirrorToTree(child, directory)
            } else if (child.isFile) {
                val mime = when (child.extension.lowercase()) {
                    "kt" -> "text/x-kotlin"
                    "java" -> "text/x-java"
                    "json" -> "application/json"
                    "xml" -> "application/xml"
                    "png" -> "image/png"
                    "jpg", "jpeg" -> "image/jpeg"
                    "apk" -> "application/vnd.android.package-archive"
                    else -> "application/octet-stream"
                }
                val existing = destination.findFile(child.name)
                if (existing != null && !existing.isFile) require(existing.delete()) { "Unable to replace folder with file: ${child.name}" }
                val target = destination.findFile(child.name)
                    ?.takeIf { it.isFile } ?: destination.createFile(mime, child.name)
                    ?: throw IOException("Unable to create file ${child.name}")
                val sameMetadata = target.length() == child.length() && child.lastModified() > 0L && target.lastModified() == child.lastModified()
                if (!sameMetadata) {
                    val input = child.inputStream()
                    val output = app.contentResolver.openOutputStream(target.uri, "wt")
                        ?: throw IOException("Unable to write ${child.name}")
                    input.use { sourceStream -> output.use { sourceStream.copyTo(it) } }
                }
            }
        }
    }

    private inline fun <T> logged(operation: String, block: () -> T): T = try {
        block()
    } catch (error: Exception) {
        AppFileLogger.error("WorkspaceFolderAccess", "$operation failed", error)
        throw error
    }

    companion object {
        private const val KEY_URI = "tree_uri"
        private const val KEY_NAME = "tree_name"
    }
}
