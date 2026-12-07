package com.cndrih.oreshnik.tools

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.cndrih.oreshnik.AppFileLogger
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/**
 * SAF-backed project folder with a private filesystem mirror.
 *
 * SAF listings are queried explicitly so a failed provider query can never be interpreted as an
 * empty directory. Pulls are staged before replacing the mirror. A failed push leaves a durable
 * pending-change marker which prevents a later pull from discarding local edits.
 */
class WorkspaceFolderAccess(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("workspace-folder-access", Context.MODE_PRIVATE)
    val root: File = File(app.getExternalFilesDir("workspace") ?: File(app.filesDir, "workspace"), "projects")
        .apply { mkdirs() }

    val selectedUri: Uri? get() = preferences.getString(KEY_URI, null)?.let(Uri::parse)
    val selectedName: String? get() = preferences.getString(KEY_NAME, null)
    val isExternalSelected: Boolean get() = selectedUri != null
    val hasPendingLocalChanges: Boolean get() = preferences.getBoolean(KEY_PENDING_LOCAL_CHANGES, false)

    fun select(uri: Uri) = synchronized(PROCESS_LOCK) {
        logged("Select linked project folder") {
            val tree = DocumentFile.fromTreeUri(app, uri)
                ?: throw IOException("Unable to open the selected folder")
            require(tree.isDirectory && tree.canRead() && tree.canWrite()) {
                "The selected folder must allow reading and writing"
            }
            if (selectedUri == uri) {
                syncFromSelectedLocked()
                preferences.edit().putString(KEY_NAME, tree.name ?: "Project folder").apply()
                return@logged
            }

            // Fully read the new SAF tree before changing the current selection or mirror.
            val staging = newSibling("projects-stage-")
            try {
                copySelectedTreeToMirror(tree, staging)
                if (selectedUri != null) {
                    // Flush the old selection first; a failed flush must keep the old URI/mirror.
                    syncToSelectedLocked()
                } else {
                    backupPrivateSandbox()
                }
                publishSnapshot(staging) {
                    check(preferences.edit()
                        .putString(KEY_URI, uri.toString())
                        .putString(KEY_NAME, tree.name ?: "Project folder")
                        .remove(KEY_PENDING_LOCAL_CHANGES)
                        .commit()) { "Unable to save the selected project folder" }
                }
                AppFileLogger.info("WorkspaceFolderAccess", "Linked external project folder: " + (tree.name ?: "Project folder"))
            } finally {
                if (staging.exists()) staging.deleteRecursively()
            }
        }
    }

    fun clearSelection() = synchronized(PROCESS_LOCK) {
        logged("Clear linked project folder") {
            syncToSelectedLocked()
            check(preferences.edit()
                .remove(KEY_URI)
                .remove(KEY_NAME)
                .remove(KEY_PENDING_LOCAL_CHANGES)
                .commit()) { "Unable to clear the selected project folder" }
            AppFileLogger.info("WorkspaceFolderAccess", "Cleared linked project folder")
        }
    }

    fun restoreSandbox() = synchronized(PROCESS_LOCK) {
        logged("Restore private sandbox") {
            syncToSelectedLocked()
            val backupName = preferences.getString(KEY_SANDBOX_BACKUP_NAME, null) ?: LEGACY_SANDBOX_BACKUP
            val backup = File(root.parentFile, backupName)
            val linkedMirror = newSibling("projects-linked-mirror-")
            val hadMirror = root.exists()
            if (hadMirror && !root.renameTo(linkedMirror)) {
                throw IOException("Unable to preserve the linked-folder mirror before restoring the sandbox")
            }
            try {
                if (backup.exists()) {
                    if (!backup.renameTo(root)) throw IOException("Unable to restore the private workspace sandbox")
                } else {
                    if (!root.mkdirs() && !root.isDirectory) throw IOException("Unable to create a private workspace sandbox")
                }
                check(preferences.edit()
                    .remove(KEY_URI)
                    .remove(KEY_NAME)
                    .remove(KEY_SANDBOX_BACKUP_NAME)
                    .remove(KEY_PENDING_LOCAL_CHANGES)
                    .commit()) { "Unable to clear linked-folder settings after restoring the sandbox" }
            } catch (error: Exception) {
                if (backup.exists().not() && root.exists()) root.renameTo(backup)
                else if (root.exists()) root.deleteRecursively()
                if (hadMirror && linkedMirror.exists()) linkedMirror.renameTo(root)
                throw error
            }
            if (linkedMirror.exists()) linkedMirror.deleteRecursively()
        }
    }

    /**
     * Pull a current snapshot, perform the local operation, then push it.
     * The durable pending marker is owned by syncToSelectedLocked(), so a rejected
     * validation does not strand the workspace in a permanently dirty state.
     */
    fun <T> mutateLocalAndSync(block: () -> T): T = synchronized(PROCESS_LOCK) {
        if (selectedUri != null) {
            if (hasPendingLocalChanges) {
                throw IOException(
                    "A previous workspace change is still waiting to be pushed. " +
                        "Push pending changes from Tools before making another change."
                )
            }
            syncFromSelectedLocked()
        }
        val result = block()
        syncToSelectedLocked()
        result
    }

    /** Mark a potentially mutating external process before it starts touching the mirror. */
    fun markLocalChangesPending() = synchronized(PROCESS_LOCK) {
        if (selectedUri != null) {
            check(preferences.edit().putBoolean(KEY_PENDING_LOCAL_CHANGES, true).commit()) {
                "Unable to record pending workspace changes safely"
            }
        }
    }

    fun syncFromSelected() = synchronized(PROCESS_LOCK) {
        logged("Synchronize linked folder into workspace") { syncFromSelectedLocked() }
    }

    private fun syncFromSelectedLocked() {
        val uri = selectedUri ?: return
        if (hasPendingLocalChanges) {
            throw IOException(
                "Local workspace changes have not been pushed to the selected folder. " +
                    "Retry synchronization to the selected folder before pulling again."
            )
        }
        val tree = DocumentFile.fromTreeUri(app, uri)
            ?: throw IOException("Selected project folder is no longer available")
        require(tree.isDirectory && tree.canRead()) { "Read access to the selected project folder was revoked" }
        val staging = newSibling("projects-stage-")
        try {
            copySelectedTreeToMirror(tree, staging)
            publishSnapshot(staging)
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    fun selectedPathContainsGitMetadata(relativePath: String): Boolean = synchronized(PROCESS_LOCK) {
        val uri = selectedUri ?: return@synchronized false
        val segments = validateRelativePath(relativePath)
        var current = DocumentFile.fromTreeUri(app, uri)
            ?: throw IOException("Selected project folder is unavailable")
        for (segment in segments) {
            current = listChildrenChecked(current).firstOrNull { it.name == segment }
                ?: return@synchronized false
        }
        current.name == ".git" || (current.isDirectory && directoryContainsGit(current))
    }

    /** Retained for explicit callers; normal workspace deletion removes locally then pushes once. */
    fun deleteSelectedPath(relativePath: String) = synchronized(PROCESS_LOCK) {
        val uri = selectedUri ?: return@synchronized
        val segments = validateRelativePath(relativePath)
        var current = DocumentFile.fromTreeUri(app, uri)
            ?: throw IOException("Selected project folder is unavailable")
        for (segment in segments) {
            current = listChildrenChecked(current).firstOrNull { it.name == segment }
                ?: return@synchronized
        }
        require(current.name != ".git" && !(current.isDirectory && directoryContainsGit(current))) {
            "Refusing to delete a directory containing Git metadata"
        }
        require(current.delete()) { "Unable to delete " + relativePath + " in the selected folder" }
    }

    fun syncToSelected() = synchronized(PROCESS_LOCK) {
        logged("Synchronize workspace into linked folder") { syncToSelectedLocked() }
    }

    private fun syncToSelectedLocked() {
        val uri = selectedUri ?: return
        check(preferences.edit().putBoolean(KEY_PENDING_LOCAL_CHANGES, true).commit()) {
            "Unable to record the pending workspace synchronization"
        }
        val tree = DocumentFile.fromTreeUri(app, uri)
            ?: throw IOException("Selected project folder is no longer available")
        require(tree.isDirectory && tree.canWrite()) { "Write access to the selected project folder was revoked" }

        // Preflight every directory listing before performing any remote writes or deletions.
        val snapshot = LinkedHashMap<String, List<DocumentFile>>()
        snapshotSelectedTree(tree, "", snapshot)
        copyMirrorToTree(root, tree, "", snapshot)
        check(preferences.edit().remove(KEY_PENDING_LOCAL_CHANGES).commit()) {
            "Workspace files were synchronized, but the pending-change marker could not be cleared"
        }
    }

    private fun copySelectedTreeToMirror(source: DocumentFile, destination: File, depth: Int = 0) {
        if (depth > MAX_SYNC_DEPTH) throw IOException("Selected folder exceeds the safe nesting depth")
        require(source.isDirectory && source.canRead()) { "The selected folder cannot be read" }
        require(destination.mkdirs() || destination.isDirectory) { "Unable to create a temporary workspace snapshot" }
        val children = listChildrenChecked(source)
        val seenNames = HashSet<String>()
        for (child in children) {
            val name = child.name ?: throw IOException("The selected folder contains an unnamed document")
            validateDocumentName(name)
            if (!seenNames.add(name)) throw IOException("The selected folder contains duplicate document names")
            if (isInternalSyncArtifact(name)) continue
            val target = File(destination, name)
            when {
                child.isDirectory -> copySelectedTreeToMirror(child, target, depth + 1)
                child.isFile -> {
                    val input = app.contentResolver.openInputStream(child.uri)
                        ?: throw IOException("Unable to read selected file: " + name)
                    val temp = File(target.parentFile, target.name + ".oreshnik-" + UUID.randomUUID() + ".tmp")
                    try {
                        temp.parentFile?.let { require(it.mkdirs() || it.isDirectory) }
                        input.use { sourceStream -> temp.outputStream().use { sourceStream.copyTo(it) } }
                        if (!temp.renameTo(target)) throw IOException("Unable to stage selected file: " + name)
                    } finally {
                        if (temp.exists()) temp.delete()
                    }
                }
                else -> throw IOException("Unsupported document type in selected folder: " + name)
            }
        }
    }

    private fun publishSnapshot(staging: File, commitAfterPublish: () -> Unit = {}) {
        val rollback = newSibling("projects-previous-")
        val hadRoot = root.exists()
        if (hadRoot && !root.renameTo(rollback)) {
            throw IOException("Unable to preserve the current workspace before synchronization")
        }
        try {
            if (!staging.renameTo(root)) throw IOException("Unable to publish the synchronized workspace snapshot")
            commitAfterPublish()
        } catch (error: Exception) {
            if (root.exists()) root.deleteRecursively()
            if (hadRoot && !rollback.renameTo(root)) {
                throw IOException("Synchronization failed and the previous mirror remains at " + rollback.absolutePath, error)
            }
            throw error
        }
        if (rollback.exists()) rollback.deleteRecursively()
    }

    private fun backupPrivateSandbox() {
        if (!root.exists()) return
        // Never reuse a fixed backup name: preserve this sandbox even when an older backup exists.
        val backup = newSibling("projects-sandbox-backup-")
        if (!root.renameTo(backup)) throw IOException("Unable to preserve the private sandbox before linking the selected folder")
        if (!preferences.edit().putString(KEY_SANDBOX_BACKUP_NAME, backup.name).commit()) {
            if (!backup.renameTo(root)) {
                throw IOException("Sandbox backup is preserved at " + backup.absolutePath + " but its location could not be saved")
            }
            throw IOException("Unable to record the private sandbox backup location")
        }
    }

    private fun snapshotSelectedTree(
        directory: DocumentFile,
        relativePath: String,
        snapshot: MutableMap<String, List<DocumentFile>>,
        depth: Int = 0
    ) {
        if (depth > MAX_SYNC_DEPTH) throw IOException("Selected folder exceeds the safe nesting depth")
        val children = listChildrenChecked(directory)
        val names = HashSet<String>()
        children.forEach { child ->
            val name = child.name ?: throw IOException("The selected folder contains an unnamed document")
            validateDocumentName(name)
            if (!names.add(name)) throw IOException("The selected folder contains duplicate document names")
        }
        snapshot[relativePath] = children
        children.filter { it.isDirectory && !isInternalSyncArtifact(it.name.orEmpty()) }
            .forEach { child -> snapshotSelectedTree(child, joinPath(relativePath, child.name!!), snapshot, depth + 1) }
    }

    private fun copyMirrorToTree(
        source: File,
        destination: DocumentFile,
        relativePath: String,
        snapshot: Map<String, List<DocumentFile>>
    ) {
        val localChildren = source.listFiles()
            ?: throw IOException("Unable to read local workspace directory: " + relativePath)
        val remoteChildren = snapshot[relativePath].orEmpty()
        val remoteByName = remoteChildren.associateBy { it.name ?: "" }
        val localNames = localChildren.map { it.name }.toSet()

        remoteChildren.filter { child ->
            val name = child.name ?: throw IOException("The selected folder contains an unnamed document")
            !isInternalSyncArtifact(name) && name !in localNames
        }.forEach { stale ->
            val name = stale.name ?: throw IOException("The selected folder contains an unnamed document")
            if (stale.isDirectory && directoryContainsGit(stale, snapshot, joinPath(relativePath, name))) {
                return@forEach
            }
            require(stale.delete()) { "Unable to remove deleted workspace item: " + name }
        }

        localChildren.forEach { child ->
            if (java.nio.file.Files.isSymbolicLink(child.toPath())) {
                // SAF cannot faithfully represent POSIX links such as npm's node_modules/.bin.
                // Keep the link in the local mirror but omit it from the linked-folder copy.
                AppFileLogger.warn("WorkspaceFolderAccess", "Skipped symbolic link during linked-folder sync: " + child.name)
                return@forEach
            }
            val name = child.name
            if (isInternalSyncArtifact(name)) return@forEach
            validateDocumentName(name)
            val remotePath = joinPath(relativePath, name)
            val existing = remoteByName[name]
            if (child.isDirectory) {
                if (existing != null && !existing.isDirectory) {
                    require(existing.delete()) { "Unable to replace file with folder: " + name }
                }
                val directory = if (existing?.isDirectory == true) existing else {
                    destination.createDirectory(name) ?: throw IOException("Unable to create folder " + name)
                }
                copyMirrorToTree(child, directory, remotePath, snapshot)
            } else if (child.isFile) {
                if (existing?.isDirectory == true) {
                    require(!directoryContainsGit(existing, snapshot, remotePath)) {
                        "Refusing to replace a directory containing Git metadata: " + name
                    }
                    require(existing.delete()) { "Unable to replace folder with file: " + name }
                }
                val file = existing?.takeIf { it.isFile }
                if (file == null || !sameContent(child, file)) {
                    writeSafFileAtomically(destination, file, child, mimeType(child.extension))
                }
            }
        }
    }

    private fun writeSafFileAtomically(parent: DocumentFile, existing: DocumentFile?, source: File, mimeType: String) {
        val finalName = source.name
        val tempName = ".oreshnik-tmp-" + UUID.randomUUID()
        val backupName = ".oreshnik-backup-" + UUID.randomUUID()
        val temp = parent.createFile(mimeType, tempName)
            ?: throw IOException("Unable to stage file " + finalName + " in the selected folder")
        var tempPublished = false
        try {
            val output = app.contentResolver.openOutputStream(temp.uri, "wt")
                ?: throw IOException("Unable to write staged file " + finalName)
            source.inputStream().use { input -> output.use { input.copyTo(it) } }
            if (!sameContent(source, temp)) throw IOException("Verification failed while staging file " + finalName)

            if (existing == null) {
                if (!temp.renameTo(finalName)) {
                    throw IOException("The selected storage provider cannot atomically publish " + finalName)
                }
                tempPublished = true
                return
            }
            if (!existing.renameTo(backupName)) {
                throw IOException("The selected storage provider cannot preserve the previous copy of " + finalName)
            }
            // A SingleDocumentFile can retain its pre-rename URI. Resolve the backup by its
            // new name rather than reusing the old wrapper for rollback or cleanup.
            try {
                listChildrenChecked(parent).firstOrNull { it.name == backupName }
                    ?: throw IOException("Previous file was moved to " + backupName +
                        " but the backup entry could not be found; it was not overwritten.")
            } catch (error: Exception) {
                throw IOException("Previous file was moved to " + backupName +
                    " but the storage provider could not verify the backup entry.", error)
            }

            if (!temp.renameTo(finalName)) {
                val backup = listChildrenChecked(parent).firstOrNull { it.name == backupName }
                if (backup == null || !backup.renameTo(finalName)) {
                    throw IOException("Replacement failed; previous file remains preserved as " + backupName)
                }
                throw IOException("The selected storage provider could not publish staged file " + finalName +
                    "; the previous copy was restored.")
            }
            tempPublished = true
            // New file is committed. Re-query by name and delete only after the provider confirms
            // the backup still exists. Cleanup failure leaves a recoverable previous copy.
            runCatching {
                val backup = listChildrenChecked(parent).firstOrNull { it.name == backupName }
                if (backup != null && !backup.delete()) {
                    throw IOException("Unable to remove SAF backup " + backupName)
                }
            }.onFailure {
                AppFileLogger.warn("WorkspaceFolderAccess", "Could not remove previous SAF backup " + backupName, it)
            }
        } finally {
            if (!tempPublished) runCatching { temp.delete() }
        }
    }

    private fun sameContent(local: File, remote: DocumentFile): Boolean {
        if (!local.isFile || !remote.isFile) return false
        val remoteInput = app.contentResolver.openInputStream(remote.uri)
            ?: throw IOException("Unable to verify selected file: " + (remote.name ?: "unknown"))
        val localDigest = digest(local.inputStream())
        val remoteDigest = remoteInput.use { digest(it) }
        return MessageDigest.isEqual(localDigest, remoteDigest)
    }

    private fun digest(input: java.io.InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        input.use {
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    private fun listChildrenChecked(directory: DocumentFile): List<DocumentFile> {
        if (!directory.isDirectory || !directory.canRead()) {
            throw IOException("Unable to read a directory in the selected project folder")
        }
        val documentId = try {
            DocumentsContract.getDocumentId(directory.uri)
        } catch (error: Exception) {
            throw IOException("Unable to identify a directory in the selected project folder", error)
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(directory.uri, documentId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val cursor = app.contentResolver.query(childrenUri, projection, null, null, null)
            ?: throw IOException("The storage provider did not return a directory listing; no files were changed")
        return cursor.use { result ->
            val column = result.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            if (column < 0) throw IOException("The storage provider returned an invalid directory listing")
            val children = ArrayList<DocumentFile>()
            while (result.moveToNext()) {
                val childId = result.getString(column)
                    ?: throw IOException("The storage provider returned an invalid document entry")
                val childUri = DocumentsContract.buildDocumentUriUsingTree(directory.uri, childId)
                val child = DocumentFile.fromSingleUri(app, childUri)
                    ?: throw IOException("Unable to open a document in the selected project folder")
                if (child.name == null) throw IOException("The selected folder contains an unnamed document")
                children += child
            }
            children
        }
    }

    private fun directoryContainsGit(directory: DocumentFile, depth: Int = 0): Boolean {
        if (depth > MAX_SYNC_DEPTH) throw IOException("Selected folder exceeds the safe nesting depth")
        return listChildrenChecked(directory).any { child ->
            child.name == ".git" || (child.isDirectory && directoryContainsGit(child, depth + 1))
        }
    }

    private fun directoryContainsGit(
        directory: DocumentFile,
        snapshot: Map<String, List<DocumentFile>>,
        relativePath: String,
        depth: Int = 0
    ): Boolean {
        if (depth > MAX_SYNC_DEPTH) throw IOException("Selected folder exceeds the safe nesting depth")
        val children = snapshot[relativePath] ?: listChildrenChecked(directory)
        return children.any { child ->
            child.name == ".git" ||
                (child.isDirectory && directoryContainsGit(child, snapshot, joinPath(relativePath, child.name.orEmpty()), depth + 1))
        }
    }

    private fun validateRelativePath(path: String): List<String> {
        require(path.isNotBlank() && !path.startsWith("/") && !path.contains('\\')) { "Use a relative project path" }
        val segments = path.split('/').filter { it.isNotBlank() }
        require(segments.isNotEmpty() && segments.none { it == "." || it == ".." }) { "Invalid project path" }
        segments.forEach(::validateDocumentName)
        return segments
    }

    private fun validateDocumentName(name: String) {
        require(name.isNotBlank() && name != "." && name != ".." &&
            !name.contains('/') && !name.contains('\\')) { "Invalid document name in selected project folder" }
    }

    private fun isInternalSyncArtifact(name: String): Boolean =
        name.startsWith(".oreshnik-tmp-") || name.startsWith(".oreshnik-backup-")

    private fun joinPath(parent: String, child: String): String =
        if (parent.isBlank()) child else parent + "/" + child

    private fun newSibling(prefix: String): File = File(root.parentFile, prefix + UUID.randomUUID())

    private fun mimeType(extension: String): String = when (extension.lowercase()) {
        "kt" -> "text/x-kotlin"
        "java" -> "text/x-java"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }

    private inline fun <T> logged(operation: String, block: () -> T): T = try {
        block()
    } catch (error: Exception) {
        AppFileLogger.error("WorkspaceFolderAccess", operation + " failed", error)
        throw error
    }

    companion object {
        private val PROCESS_LOCK = Any()
        private const val KEY_URI = "tree_uri"
        private const val KEY_NAME = "tree_name"
        private const val KEY_PENDING_LOCAL_CHANGES = "pending_local_changes"
        private const val KEY_SANDBOX_BACKUP_NAME = "sandbox_backup_name"
        private const val LEGACY_SANDBOX_BACKUP = "projects-sandbox-backup"
        private const val MAX_SYNC_DEPTH = 128
    }
}
