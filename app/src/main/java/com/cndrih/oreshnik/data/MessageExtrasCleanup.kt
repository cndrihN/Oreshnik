package com.cndrih.oreshnik.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Conversation extras and attachment cleanup, independent of the Activity UI. */
internal class MessageExtrasCleanup(
    private val context: Context,
    private val extrasStore: MessageExtrasStore
) {
    suspend fun purgeSession(
        sessionId: String,
        deletedMessageKeys: List<Pair<String, Long>>,
        pendingPaths: Collection<String>,
        discardPendingAttachments: Boolean = false
    ) = withContext(Dispatchers.IO) {
        deletedMessageKeys.forEach { (role, createdAt) ->
            extrasStore.get(sessionId, role, createdAt)
        }
        val all = extrasStore.allPersisted()
        val prefix = "session_" + sessionId + "_"
        val doomedKeys = all.keys.filter { it.startsWith(prefix) }.toSet()
        val composerPaths = pendingPaths.filter { it.isNotBlank() }
        val doomedFiles = doomedKeys.flatMap { key -> all[key]?.let(extrasStore::filesIn).orEmpty() } +
            extrasStore.inMemoryFilesFor(sessionId) +
            if (discardPendingAttachments) composerPaths else emptyList()
        val stillUsed = all.filterKeys { it !in doomedKeys }.values.flatMap(extrasStore::filesIn) +
            extrasStore.inMemoryFilesExcluding(sessionId) +
            if (discardPendingAttachments) emptyList() else composerPaths

        AttachmentCleanupPolicy.unreferencedFiles(
            attachmentDirectory = AttachmentUtils.dir(context),
            candidatePaths = doomedFiles,
            referencedPaths = stillUsed
        ).forEach { file -> runCatching { if (file.exists()) file.delete() } }
        extrasStore.removeSession(sessionId)
    }
}
