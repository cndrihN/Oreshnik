package com.cndrih.oreshnik.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceFileToolTest {
    @Test
    fun canWriteReadListAndDeleteWorkspaceFiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceFileTool(context)
        val file = "tests/sample.kt"
        val write = tool.execute(ToolRequest(mapOf("action" to "write", "path" to file, "content" to "fun main() = Unit")))
        assertTrue(write.output, write.success)
        val read = tool.execute(ToolRequest(mapOf("action" to "read", "path" to file)))
        assertTrue(read.success)
        assertTrue(read.output.contains("fun main"))
        val list = tool.execute(ToolRequest(mapOf("action" to "list", "path" to "tests")))
        assertTrue(list.success)
        assertTrue(list.output.contains("sample.kt"))
        val delete = tool.execute(ToolRequest(mapOf("action" to "delete", "path" to file)))
        assertTrue(delete.success)
    }

    @Test
    fun listsWorkspaceRootWithDot(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceFileTool(context)
        val write = tool.execute(ToolRequest(mapOf(
            "action" to "write", "path" to "root-list-check.txt", "content" to "visible"
        )))
        assertTrue(write.output, write.success)
        val list = tool.execute(ToolRequest(mapOf("action" to "list", "path" to ".")))
        assertTrue(list.output, list.success)
        assertTrue(list.output.contains("root-list-check.txt"))
        tool.execute(ToolRequest(mapOf("action" to "delete", "path" to "root-list-check.txt")))
    }

    @Test
    fun listWithoutPathListsWorkspaceRoot(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceFileTool(context)
        val marker = "root-list-no-path-check.txt"
        val write = tool.execute(ToolRequest(mapOf(
            "action" to "write", "path" to marker, "content" to "visible"
        )))
        assertTrue(write.output, write.success)

        val list = tool.execute(ToolRequest(mapOf("action" to "list")))
        assertTrue(list.output, list.success)
        assertTrue(list.output.contains(marker))
        tool.execute(ToolRequest(mapOf("action" to "delete", "path" to marker)))
    }

    @Test
    fun readWithoutPathReturnsActionableMissingPathError() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceFileTool(context)
        val result = tool.execute(ToolRequest(mapOf("action" to "read")))
        assertFalse(result.success)
        assertTrue(result.errorCode == "missing_path")
        assertTrue(result.output.contains("requires a non-empty"))
    }

    @Test
    fun createsNestedDirectoriesAndDeletesOnlyEmptyFolders() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceFileTool(context)
        val mkdir = tool.execute(ToolRequest(mapOf("action" to "mkdir", "path" to "nested/a/b")))
        assertTrue(mkdir.output, mkdir.success)

        val write = tool.execute(ToolRequest(mapOf(
            "action" to "write", "path" to "nested/a/b/file.txt", "content" to "sample"
        )))
        assertTrue(write.output, write.success)

        val blocked = tool.execute(ToolRequest(mapOf("action" to "delete", "path" to "nested/a/b")))
        assertFalse(blocked.success)
        assertTrue(blocked.output.contains("not empty"))

        val deleteFile = tool.execute(ToolRequest(mapOf("action" to "delete", "path" to "nested/a/b/file.txt")))
        assertTrue(deleteFile.output, deleteFile.success)
        val deleteDirectory = tool.execute(ToolRequest(mapOf("action" to "delete", "path" to "nested/a/b")))
        assertTrue(deleteDirectory.output, deleteDirectory.success)
    }

    @Test
    fun rejectsPathTraversalOutsideWorkspace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceFileTool(context)
        val result = tool.execute(ToolRequest(mapOf(
            "action" to "write", "path" to "../../private.txt", "content" to "must not escape"
        )))
        assertFalse(result.success)
        assertTrue(result.output.contains("escapes") || result.output.contains("relative"))
    }

    @Test
    fun rejectsOversizedWrite() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceFileTool(context)
        val result = tool.execute(ToolRequest(mapOf(
            "action" to "write", "path" to "large.txt", "content" to "x".repeat(1_048_577)
        )))
        assertFalse(result.success)
        assertTrue(result.output.contains("1 MB"))
    }
}
