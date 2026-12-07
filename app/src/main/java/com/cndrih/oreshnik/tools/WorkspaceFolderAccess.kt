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
    private data class SafEntry(
        val document: DocumentFile,
        val name: String,
        val mimeType: String?,
        val flags: Long,
        val size: Long,
        val lastModified: Long
    ) {
        val uri: Uri get() = document.uri
        val isDirectory: Boolean
            get() = mimeType?.let { it == DocumentsContract.Document.MIME_TYPE_DIR } ?: document.isDirectory
        val isFile: Boolean
            get() = mimeType?.let { it != DocumentsContract.Document.MIME_TYPE_DIR } ?: document.isFile
    }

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

    /**
     * Refresh and publish only the path being changed. Arbitrary shell/build commands still use
     * full-tree synchronization, but a one-file write, mkdir or delete no longer walks the entire
     * linked folder twice.
     *
     * Validation runs between the targeted pull and the durable pending marker. A rejected local
     * operation therefore cannot strand the mirror as dirty. The pending marker is set immediately
     * before the selected SAF document is changed and is cleared only after publication succeeds.
     */
    fun <T> mutatePathAndSync(relativePath: String, block: () -> T): T = synchronized(PROCESS_LOCK) {
        val uri = selectedUri
        if (uri != null) {
            if (hasPendingLocalChanges) {
                throw IOException(
                    "A previous workspace change is still waiting to be pushed. " +
                        "Push pending changes from Tools before making another change."
                )
            }
            syncPathFromSelectedLocked(uri, relativePath)
        }
        val result = block()
        if (uri != null) syncPathToSelectedLocked(uri, relativePath)
        result
    }

    /** Inspect the freshly pulled mirror without issuing a second recursive SAF traversal. */
    fun localPathContainsGitMetadata(target: File): Boolean {
        val base = root.canonicalFile
        val canonical = target.canonicalFile
        require(canonical.toPath().startsWith(base.toPath())) {
            "Git metadata check escaped the selected workspace"
        }
        if (!canonical.isDirectory || java.nio.file.Files.isSymbolicLink(canonical.toPath())) return false
        val pending = java.util.ArrayDeque<File>()
        pending.add(canonical)
        while (pending.isNotEmpty()) {
            val directory = pending.removeFirst()
            val children = directory.listFiles()
                ?: throw IOException("Unable to inspect workspace directory: " + directory.name)
            for (child in children) {
                if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                if (child.name == ".git") return true
                if (child.isDirectory) pending.add(child)
            }
        }
        return false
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
        var selectedEntry: SafEntry? = null
        for (segment in segments) {
            val entry = listChildrenChecked(current).firstOrNull { it.name == segment }
                ?: return@synchronized false
            selectedEntry = entry
            current = entry.document
        }
        selectedEntry?.name == ".git" ||
            (selectedEntry?.isDirectory == true && directoryContainsGit(current))
    }

    /** Retained for explicit callers; normal workspace deletion removes locally then pushes once. */
    fun deleteSelectedPath(relativePath: String) = synchronized(PROCESS_LOCK) {
        val uri = selectedUri ?: return@synchronized
        val segments = validateRelativePath(relativePath)
        var current = DocumentFile.fromTreeUri(app, uri)
            ?: throw IOException("Selected project folder is unavailable")
        var selectedEntry: SafEntry? = null
        for (segment in segments) {
            val entry = listChildrenChecked(current).firstOrNull { it.name == segment }
                ?: return@synchronized
            selectedEntry = entry
            current = entry.document
        }
        require(selectedEntry?.name != ".git" &&
            !(selectedEntry?.isDirectory == true && directoryContainsGit(current))) {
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
        val snapshot = LinkedHashMap<String, List<SafEntry>>()
        snapshotSelectedTree(tree, "", snapshot)
        copyMirrorToTree(root, tree, "", snapshot)
        check(preferences.edit().remove(KEY_PENDING_LOCAL_CHANGES).commit()) {
            "Workspace files were synchronized, but the pending-change marker could not be cleared"
        }
    }

    private fun syncPathFromSelectedLocked(uri: Uri, relativePath: String) {
        val segments = validateRelativePath(relativePath)
        require(segments.none(::isInternalSyncArtifact)) { "Internal workspace synchronization paths are protected" }
        val tree = DocumentFile.fromTreeUri(app, uri)
            ?: throw IOException("Selected project folder is no longer available")
        require(tree.isDirectory && tree.canRead()) { "Read access to the selected project folder was revoked" }

        var remoteParent = tree
        for ((index, segment) in segments.dropLast(1).withIndex()) {
            val entry = listChildrenChecked(remoteParent).firstOrNull { it.name == segment }
            if (entry == null) {
                val stalePath = segments.take(index + 1).joinToString("/")
                removeLocalPath(resolveLocalWorkspacePath(stalePath))
                return
            }
            if (!entry.isDirectory) {
                throw IOException("A file blocks the selected-folder parent directory: " + segment)
            }
            remoteParent = entry.document
        }

        val entry = listChildrenChecked(remoteParent).firstOrNull { it.name == segments.last() }
        val localTarget = resolveLocalWorkspacePath(relativePath)
        when {
            entry == null -> removeLocalPath(localTarget)
            entry.isDirectory -> {
                val parent = localTarget.parentFile
                    ?: throw IOException("Workspace target has no parent directory")
                require(parent.mkdirs() || parent.isDirectory) { "Unable to create workspace target parent" }
                val staging = File(parent, ".oreshnik-stage-" + UUID.randomUUID())
                try {
                    copySelectedTreeToMirror(entry.document, staging)
                    publishLocalDirectory(staging, localTarget)
                } finally {
                    if (staging.exists()) staging.deleteRecursively()
                }
            }
            entry.isFile -> {
                val parent = localTarget.parentFile
                    ?: throw IOException("Workspace target has no parent directory")
                require(parent.mkdirs() || parent.isDirectory) { "Unable to create workspace target parent" }
                val temp = File(parent, localTarget.name + ".oreshnik-" + UUID.randomUUID() + ".tmp")
                try {
                    val input = app.contentResolver.openInputStream(entry.uri)
                        ?: throw IOException("Unable to read selected file: " + entry.name)
                    input.use { source -> temp.outputStream().use { source.copyTo(it) } }
                    moveLocalFileAtomically(temp, localTarget)
                } finally {
                    if (temp.exists()) temp.delete()
                }
            }
            else -> throw IOException("Unsupported document type in selected project folder: " + entry.name)
        }
    }

    private fun syncPathToSelectedLocked(uri: Uri, relativePath: String) {
        val segments = validateRelativePath(relativePath)
        require(segments.none(::isInternalSyncArtifact)) { "Internal workspace synchronization paths are protected" }
        val tree = DocumentFile.fromTreeUri(app, uri)
            ?: throw IOException("Selected project folder is no longer available")
        require(tree.isDirectory && tree.canWrite()) { "Write access to the selected project folder was revoked" }

        val localTarget = resolveLocalWorkspacePath(relativePath)
        val localParent = localTarget.parentFile
            ?: throw IOException("Workspace target has no parent directory")
        require(localParent.isDirectory) { "Workspace parent directory does not exist" }

        var remoteParent = tree
        var localParentPath = root
        var missingRemoteParent = false
        val parentsToCreate = mutableListOf<String>()
        for (segment in segments.dropLast(1)) {
            val localDirectory = File(localParentPath, segment)
            require(localDirectory.isDirectory && !java.nio.file.Files.isSymbolicLink(localDirectory.toPath())) {
                "Workspace parent directory is missing or is not a regular directory"
            }
            val existingParent = if (missingRemoteParent) null else {
                listChildrenChecked(remoteParent).firstOrNull { it.name == segment }
            }
            when {
                existingParent == null -> {
                    missingRemoteParent = true
                    parentsToCreate += segment
                }
                existingParent.isDirectory -> remoteParent = existingParent.document
                else -> throw IOException("A file blocks the selected-folder parent directory: " + segment)
            }
            localParentPath = localDirectory
        }

        val finalName = segments.last()
        val existingBeforeWrite = if (missingRemoteParent) null else {
            listChildrenChecked(remoteParent).firstOrNull { it.name == finalName }
        }
        when {
            !localTarget.exists() && existingBeforeWrite != null -> {
                require(existingBeforeWrite.name != ".git" &&
                    !(existingBeforeWrite.isDirectory && directoryContainsGit(existingBeforeWrite.document))) {
                    "Refusing to delete selected-folder data containing Git metadata"
                }
            }
            localTarget.isFile && existingBeforeWrite?.isDirectory == true -> {
                require(!directoryContainsGit(existingBeforeWrite.document)) {
                    "Refusing to replace a selected-folder directory containing Git metadata: " + finalName
                }
            }
        }

        check(preferences.edit().putBoolean(KEY_PENDING_LOCAL_CHANGES, true).commit()) {
            "Unable to record the pending workspace change"
        }
        parentsToCreate.forEach { segment ->
            remoteParent = remoteParent.createDirectory(segment)
                ?: throw IOException("Unable to create selected-folder directory: " + segment)
        }
        val existing = listChildrenChecked(remoteParent).firstOrNull { it.name == finalName }
        when {
            !localTarget.exists() -> {
                if (existing != null) {
                    require(existing.name != ".git" &&
                        !(existing.isDirectory && directoryContainsGit(existing.document))) {
                        "Refusing to delete selected-folder data containing Git metadata"
                    }
                    require(existing.document.delete()) { "Unable to delete selected-folder item: " + finalName }
                }
            }
            localTarget.isDirectory -> {
                require(!java.nio.file.Files.isSymbolicLink(localTarget.toPath())) {
                    "Symbolic-link directories cannot be synchronized to a selected folder"
                }
                if (existing != null && !existing.isDirectory) {
                    require(existing.document.delete()) { "Unable to replace selected-folder file with directory: " + finalName }
                }
                if (existing?.isDirectory != true) {
                    remoteParent.createDirectory(finalName)
                        ?: throw IOException("Unable to create selected-folder directory: " + finalName)
                }
            }
            localTarget.isFile -> {
                if (existing?.isDirectory == true) {
                    require(!directoryContainsGit(existing.document)) {
                        "Refusing to replace a selected-folder directory containing Git metadata: " + finalName
                    }
                    require(existing.document.delete()) { "Unable to replace selected-folder directory with file: " + finalName }
                }
                val remoteFileEntry = existing?.takeIf { it.isFile }
                if (remoteFileEntry == null || !sameContent(localTarget, remoteFileEntry)) {
                    writeSafFileAtomically(remoteParent, remoteFileEntry?.document, localTarget, mimeType(localTarget.extension))
                }
            }
            else -> throw IOException("Workspace target is not a regular file or directory")
        }

        check(preferences.edit().remove(KEY_PENDING_LOCAL_CHANGES).commit()) {
            "Workspace path was synchronized, but the pending-change marker could not be cleared"
        }
    }

    private fun resolveLocalWorkspacePath(relativePath: String): File {
        val segments = validateRelativePath(relativePath)
        require(segments.none(::isInternalSyncArtifact)) {
            "Internal workspace synchronization paths are protected"
        }
        var path = root.toPath()
        segments.forEach { segment ->
            path = path.resolve(segment)
            require(!java.nio.file.Files.isSymbolicLink(path)) {
                "Workspace mutations do not follow symbolic links: " + relativePath
            }
        }
        val base = root.canonicalFile
        val candidate = path.toFile().canonicalFile
        require(candidate.toPath().startsWith(base.toPath()) && candidate != base) {
            "Workspace path escapes the selected project folder"
        }
        return candidate
    }

    private fun removeLocalPath(target: File) {
        if (java.nio.file.Files.isSymbolicLink(target.toPath())) {
            java.nio.file.Files.deleteIfExists(target.toPath())
        } else if (target.isDirectory) {
            if (!target.deleteRecursively()) throw IOException("Unable to remove stale workspace directory: " + target.name)
        } else if (target.exists() && !target.delete()) {
            throw IOException("Unable to remove stale workspace file: " + target.name)
        }
    }

    private fun publishLocalDirectory(staging: File, target: File) {
        val parent = target.parentFile ?: throw IOException("Workspace target has no parent directory")
        val backup = File(parent, ".oreshnik-backup-" + UUID.randomUUID())
        val hadTarget = target.exists()
        if (hadTarget && !target.renameTo(backup)) {
            throw IOException("Unable to preserve the current workspace directory before synchronization")
        }
        try {
            if (!staging.renameTo(target)) throw IOException("Unable to publish the selected-folder directory snapshot")
        } catch (error: Exception) {
            if (target.exists()) target.deleteRecursively()
            if (hadTarget && !backup.renameTo(target)) {
                throw IOException("Directory synchronization failed and the previous copy remains at " + backup.absolutePath, error)
            }
            throw error
        }
        if (backup.exists()) backup.deleteRecursively()
    }

    private fun moveLocalFileAtomically(temp: File, target: File) {
        try {
            java.nio.file.Files.move(
                temp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } catch (unsupported: java.nio.file.AtomicMoveNotSupportedException) {
            throw IOException("This filesystem cannot atomically update the selected workspace file; the previous file was left unchanged.", unsupported)
        }
    }

    private fun copySelectedTreeToMirror(source: DocumentFile, destination: File, depth: Int = 0) {
        if (depth > MAX_SYNC_DEPTH) throw IOException("Selected folder exceeds the safe nesting depth")
        // The checked child cursor below is the authoritative access check; avoid a separate
        // provider metadata query for every nested directory.
        require(destination.mkdirs() || destination.isDirectory) { "Unable to create a temporary workspace snapshot" }
        val children = listChildrenChecked(source)
        val seenNames = HashSet<String>()
        for (child in children) {
            val name = child.name
            validateDocumentName(name)
            if (!seenNames.add(name)) throw IOException("The selected folder contains duplicate document names")
            if (isInternalSyncArtifact(name)) continue
            val target = File(destination, name)
            when {
                child.isDirectory -> copySelectedTreeToMirror(child.document, target, depth + 1)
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
        snapshot: MutableMap<String, List<SafEntry>>,
        depth: Int = 0
    ) {
        if (depth > MAX_SYNC_DEPTH) throw IOException("Selected folder exceeds the safe nesting depth")
        val children = listChildrenChecked(directory)
        val names = HashSet<String>()
        children.forEach { child ->
            val name = child.name
            validateDocumentName(name)
            if (!names.add(name)) throw IOException("The selected folder contains duplicate document names")
        }
        snapshot[relativePath] = children
        children.filter { it.isDirectory && !isInternalSyncArtifact(it.name) }
            .forEach { child ->
                snapshotSelectedTree(child.document, joinPath(relativePath, child.name), snapshot, depth + 1)
            }
    }

    private fun copyMirrorToTree(
        source: File,
        destination: DocumentFile,
        relativePath: String,
        snapshot: Map<String, List<SafEntry>>
    ) {
        val localChildren = source.listFiles()
            ?: throw IOException("Unable to read local workspace directory: " + relativePath)
        val remoteChildren = snapshot[relativePath].orEmpty()
        val remoteByName = remoteChildren.associateBy { it.name }
        val localNames = localChildren.map { it.name }.toSet()

        remoteChildren.filter { child ->
            val name = child.name
            !isInternalSyncArtifact(name) && name !in localNames
        }.forEach { stale ->
            val name = stale.name
            if (stale.isDirectory && directoryContainsGit(stale.document, snapshot, joinPath(relativePath, name))) {
                return@forEach
            }
            require(stale.document.delete()) { "Unable to remove deleted workspace item: " + name }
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
                    require(existing.document.delete()) { "Unable to replace file with folder: " + name }
                }
                val directory = if (existing?.isDirectory == true) existing.document else {
                    destination.createDirectory(name) ?: throw IOException("Unable to create folder " + name)
                }
                copyMirrorToTree(child, directory, remotePath, snapshot)
            } else if (child.isFile) {
                if (existing?.isDirectory == true) {
                    require(!directoryContainsGit(existing.document, snapshot, remotePath)) {
                        "Refusing to replace a directory containing Git metadata: " + name
                    }
                    require(existing.document.delete()) { "Unable to replace folder with file: " + name }
                }
                val fileEntry = existing?.takeIf { it.isFile }
                if (fileEntry == null || !sameContent(child, fileEntry)) {
                    writeSafFileAtomically(destination, fileEntry?.document, child, mimeType(child.extension))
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
                if (backup == null || !backup.document.renameTo(finalName)) {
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
                if (backup != null && !backup.document.delete()) {
                    throw IOException("Unable to remove SAF backup " + backupName)
                }
            }.onFailure {
                AppFileLogger.warn("WorkspaceFolderAccess", "Could not remove previous SAF backup " + backupName, it)
            }
        } finally {
            if (!tempPublished) runCatching { temp.delete() }
        }
    }

    private fun sameContent(local: File, remote: SafEntry): Boolean {
        if (!local.isFile || !remote.isFile) return false
        if (remote.size >= 0L && local.length() != remote.size) return false
        val remoteInput = app.contentResolver.openInputStream(remote.uri)
            ?: throw IOException("Unable to verify selected file: " + remote.name)
        val localDigest = digest(local.inputStream())
        val remoteDigest = remoteInput.use { digest(it) }
        return MessageDigest.isEqual(localDigest, remoteDigest)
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

    private fun listChildrenChecked(directory: DocumentFile): List<SafEntry> {
        // All callers supply a tree root or a directory whose MIME type was already checked.
        // Query child metadata together rather than issuing per-entry DocumentFile property queries.
        val documentId = try {
            DocumentsContract.getDocumentId(directory.uri)
        } catch (error: Exception) {
            throw IOException("Unable to identify a directory in the selected project folder", error)
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(directory.uri, documentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val cursor = app.contentResolver.query(childrenUri, projection, null, null, null)
            ?: throw IOException("The storage provider did not return a directory listing; no files were changed")
        return cursor.use { result ->
            val idColumn = result.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = result.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = result.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val flagsColumn = result.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
            val sizeColumn = result.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedColumn = result.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (idColumn < 0 || nameColumn < 0 || mimeColumn < 0) {
                throw IOException("The storage provider returned an incomplete directory listing")
            }
            val children = ArrayList<SafEntry>()
            while (result.moveToNext()) {
                val childId = result.getString(idColumn)
                    ?: throw IOException("The storage provider returned an invalid document entry")
                val name = result.getString(nameColumn)
                    ?: throw IOException("The selected folder contains an unnamed document")
                val mimeType = result.getString(mimeColumn)
                    ?: throw IOException("The storage provider returned a document without a MIME type: " + name)
                val flags = if (flagsColumn >= 0 && !result.isNull(flagsColumn)) result.getLong(flagsColumn) else 0L
                val size = if (sizeColumn >= 0 && !result.isNull(sizeColumn)) result.getLong(sizeColumn) else -1L
                val modified = if (modifiedColumn >= 0 && !result.isNull(modifiedColumn)) result.getLong(modifiedColumn) else -1L
                val childUri = DocumentsContract.buildDocumentUriUsingTree(directory.uri, childId)
                val child = DocumentFile.fromSingleUri(app, childUri)
                    ?: throw IOException("Unable to open a document in the selected project folder")
                children += SafEntry(child, name, mimeType, flags, size, modified)
            }
            children
        }
    }

    private fun directoryContainsGit(directory: DocumentFile, depth: Int = 0): Boolean {
        if (depth > MAX_SYNC_DEPTH) throw IOException("Selected folder exceeds the safe nesting depth")
        return listChildrenChecked(directory).any { child ->
            child.name == ".git" ||
                (child.isDirectory && directoryContainsGit(child.document, depth + 1))
        }
    }

    private fun directoryContainsGit(
        directory: DocumentFile,
        snapshot: Map<String, List<SafEntry>>,
        relativePath: String,
        depth: Int = 0
    ): Boolean {
        if (depth > MAX_SYNC_DEPTH) throw IOException("Selected folder exceeds the safe nesting depth")
        val children = snapshot[relativePath] ?: listChildrenChecked(directory)
        return children.any { child ->
            child.name == ".git" ||
                (child.isDirectory && directoryContainsGit(
                    child.document, snapshot, joinPath(relativePath, child.name), depth + 1
                ))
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
        name.startsWith(".oreshnik-tmp-") ||
            name.startsWith(".oreshnik-backup-") ||
            name.startsWith(".oreshnik-stage-") ||
            name.contains(".oreshnik-tmp-") ||
            (name.contains(".oreshnik-") && name.endsWith(".tmp"))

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
