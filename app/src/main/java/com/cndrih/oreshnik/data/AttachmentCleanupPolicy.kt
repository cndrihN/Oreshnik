package com.cndrih.oreshnik.data

import java.io.File
import java.nio.file.Files

/**
 * Keeps attachment cleanup confined to files owned by the app and preserves files that are
 * still referenced by another message/session. Paths are canonicalized before comparing them
 * so aliases cannot cause a shared attachment to be removed twice or escape the attachment root.
 */
internal object AttachmentCleanupPolicy {
    fun unreferencedFiles(
        attachmentDirectory: File,
        candidatePaths: Collection<String>,
        referencedPaths: Collection<String>
    ): List<File> {
        val root = runCatching { attachmentDirectory.canonicalFile }.getOrNull() ?: return emptyList()
        val rootPrefix = root.path.trimEnd(File.separatorChar) + File.separator
        val referenced = referencedPaths.mapNotNull(::canonicalPath).map { it.path }.toSet()

        return candidatePaths.mapNotNull { path ->
            val original = File(path)
            if (runCatching { Files.isSymbolicLink(original.toPath()) }.getOrDefault(true)) {
                return@mapNotNull null
            }
            val canonical = canonicalPath(path) ?: return@mapNotNull null
            if (!canonical.path.startsWith(rootPrefix)) return@mapNotNull null
            if (!canonical.isFile || canonical.path in referenced) return@mapNotNull null
            canonical
        }.distinctBy { it.path }
    }

    private fun canonicalPath(path: String): File? =
        runCatching { File(path).canonicalFile }.getOrNull()
}
