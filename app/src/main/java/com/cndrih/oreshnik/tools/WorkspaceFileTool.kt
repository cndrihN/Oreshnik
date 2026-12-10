package com.cndrih.oreshnik.tools

import com.cndrih.oreshnik.AppFileLogger
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Project files are confined to Oreshnik's app-private workspace directory. */
class WorkspaceFileTool(
    context: Context,
    private val changeSet: WorkspaceChangeSetStore = WorkspaceChangeSetStore(context),
    private val workspaceAccess: WorkspaceFolderAccess = WorkspaceFolderAccess(context)
) : AgentTool {
    private val root = workspaceAccess.root
    override val descriptor = ToolDescriptor(
        id = "workspace_files",
        name = "Project workspace files",
        description = "Manage files in the currently selected Oreshnik project folder (or the private sandbox when none is selected). Actions: list, read, write, mkdir, delete, stage_write, stage_delete, changes, discard_changes. Applying staged changes is only available from the user-reviewed workspace screen. Paths are relative to the workspace root. Read/write content is limited to 1 MB per operation.",
        permissionLabel = "Read and modify files in the selected Oreshnik project folder"
    )

    override suspend fun execute(request: ToolRequest): ToolResult {
        return try {
        val action = request.arguments["action"].orEmpty().trim().lowercase()
        val path = request.arguments["path"].orEmpty()
        if (WorkspaceFileArgumentPolicy.isMissingRequiredPath(action, path)) {
            return ToolResult(false, WorkspaceFileArgumentPolicy.missingPathMessage(action), "missing_path")
        }
        // Match workspace_command_run: read-only file operations refresh the selected SAF folder
        // into the app-private mirror first. Do not pull while local writes are awaiting push-back.
        if (action in setOf("list", "read") &&
            workspaceAccess.isExternalSelected && !workspaceAccess.hasPendingLocalChanges
        ) {
            workspaceAccess.syncFromSelected()
        }
        val target = if ((path.isBlank() || (action == "list" && path.trim() == ".")) &&
            action in setOf("list", "changes", "apply_changes", "discard_changes")) root else resolve(path)
        when (action) {
            "list" -> {
                val directory = if (path.isBlank() || path.trim() == ".") root else target
                require(directory.exists() && directory.isDirectory) { "Directory does not exist" }
                val entries = directory.listFiles()?.sortedBy { it.name.lowercase() }.orEmpty()
                ToolResult(true, if (entries.isEmpty()) "(empty directory)" else entries.joinToString("\n") {
                    (if (it.isDirectory) "[DIR] " else "[FILE] ") + it.name +
                        if (it.isFile) " (" + it.length() + " bytes)" else ""
                }.take(20_000))
            }
            "read" -> {
                require(target.exists() && target.isFile) { "File does not exist" }
                require(target.length() <= MAX_BYTES) { "File exceeds 1 MB read limit" }
                ToolResult(true, target.readText(Charsets.UTF_8))
            }
            "write" -> {
                val content = request.arguments["content"] ?: return ToolResult(
                    false, WorkspaceFileArgumentPolicy.missingContentMessage(action), "missing_content"
                )
                val bytes = content.toByteArray(Charsets.UTF_8)
                require(bytes.size <= MAX_BYTES) { "Content exceeds 1 MB write limit" }
                requireNoSymbolicLinkSegments(path)
                require(!isGitMetadataTarget(target)) { "Writes inside .git metadata are blocked to protect repository integrity" }
                workspaceAccess.mutatePathAndSync(path) { writeLocalAtomically(target, content) }
                ToolResult(true, "Wrote " + bytes.size + " bytes to " + relative(target))
            }
            "stage_write" -> {
                val content = request.arguments["content"] ?: return ToolResult(
                    false, WorkspaceFileArgumentPolicy.missingContentMessage(action), "missing_content"
                )
                requireNoSymbolicLinkSegments(path)
                require(!isGitMetadataTarget(target)) { "Staging writes inside .git metadata is blocked" }
                ToolResult(true, changeSet.stageWrite(path, content))
            }
            "stage_delete" -> {
                requireNoSymbolicLinkSegments(path)
                require(!isGitMetadataTarget(target)) { "Staging deletes inside .git metadata is blocked" }
                ToolResult(true, changeSet.stageDelete(path))
            }
            "changes" -> {
                val changes = changeSet.list()
                ToolResult(true, if (changes.isEmpty()) "No staged changes" else changes.joinToString("\n") {
                    it.action.uppercase() + " " + it.path + " (" + it.bytes + " bytes)" +
                        if (it.isNew) " · new file" else ""
                })
            }
            "apply_changes" -> ToolResult(false,
                "Applying a staged change set requires explicit confirmation in Project workspace > Review changes. The agent cannot bypass that user approval.",
                "user_confirmation_required")
            "discard_changes" -> ToolResult(true, changeSet.discard(path.takeIf { it.isNotBlank() }))
            "mkdir" -> {
                requireNoSymbolicLinkSegments(path)
                require(!isGitMetadataTarget(target)) { "Creating directories inside .git metadata is blocked" }
                workspaceAccess.mutatePathAndSync(path) {
                    require(target.mkdirs() || target.isDirectory) { "Unable to create directory" }
                }
                ToolResult(true, "Created directory " + relative(target))
            }
            "delete" -> {
                require(target != root) { "Workspace root cannot be deleted" }
                requireNoSymbolicLinkSegments(path)
                require(!isGitMetadataTarget(target)) { "Mutations inside .git metadata are blocked to protect repository integrity" }
                workspaceAccess.mutatePathAndSync(path) {
                    require(target.exists()) { "Path does not exist" }
                    if (target.isDirectory) {
                        require(!workspaceAccess.localPathContainsGitMetadata(target)) {
                            "Cannot delete this directory because it contains Git metadata"
                        }
                        require(target.listFiles()?.isEmpty() == true) {
                            "Directory is not empty; delete its contents first"
                        }
                    }
                    require(target.delete()) { "Unable to delete path" }
                }
                ToolResult(true, "Deleted " + relative(target))
            }
            else -> ToolResult(false,
                "Unsupported action. Use list, read, write, mkdir, delete, stage_write, stage_delete, changes or discard_changes.",
                "invalid_action")
        }
    } catch (error: IllegalArgumentException) {
        AppFileLogger.warn("WorkspaceFiles", "Rejected workspace file request: " + (error.message ?: "invalid arguments"))
        ToolResult(false, error.message ?: "Invalid workspace request", "invalid_arguments")
        } catch (error: Exception) {
            AppFileLogger.error("WorkspaceFiles", "Workspace file operation failed", error)
            ToolResult(false, error.message ?: "Workspace operation failed", "workspace_error")
        }
    }

    private fun writeLocalAtomically(target: File, content: String) {
        val parent = target.parentFile ?: throw IllegalArgumentException("Workspace target has no parent directory")
        require(parent.mkdirs() || parent.isDirectory) { "Unable to create parent directory" }
        val temp = File(parent, target.name + ".oreshnik-tmp-" + UUID.randomUUID())
        try {
            FileOutputStream(temp).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            require(!target.exists() || target.isFile) { "The target path is not a regular file" }
            try {
                Files.move(
                    temp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IllegalStateException(
                    "This filesystem cannot atomically replace workspace files; the previous file was left unchanged.",
                    unsupported
                )
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun requireNoSymbolicLinkSegments(path: String) {
        var current = root.toPath()
        path.split('/').filter { it.isNotBlank() }.forEach { segment ->
            current = current.resolve(segment)
            require(!Files.isSymbolicLink(current)) {
                "Workspace mutations do not follow symbolic links: " + path
            }
        }
    }

    private fun isGitMetadataTarget(target: File): Boolean {
        val rootPath = root.canonicalFile.toPath()
        val targetPath = target.canonicalFile.toPath()
        if (!targetPath.startsWith(rootPath)) return true
        return rootPath.relativize(targetPath).any { it.toString() == ".git" }
    }

    private fun resolve(path: String): File {
        require(path.isNotBlank()) { "A relative path is required" }
        require(!path.startsWith("/") && !path.contains('\\')) { "Only relative workspace paths are allowed" }
        val base = root.canonicalFile
        val file = File(base, path).canonicalFile
        require(file.path.startsWith(base.path + File.separator)) { "Path escapes the workspace root" }
        return file
    }

    private fun relative(file: File): String =
        file.canonicalPath.removePrefix(root.canonicalPath).trimStart(File.separatorChar)

    companion object { private const val MAX_BYTES = 1_048_576 }
}
