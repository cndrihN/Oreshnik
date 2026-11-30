package com.cndrih.oreshnik.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceChangeSetStoreTest {
    private fun context() = ApplicationProvider.getApplicationContext<Context>()
    private fun root(context: Context) =
        File(context.getExternalFilesDir("workspace") ?: File(context.filesDir, "workspace"), "projects").apply { mkdirs() }

    @Test
    fun stagesAndAppliesSeveralFilesTogether() {
        val context = context()
        val store = WorkspaceChangeSetStore(context)
        store.discard()
        val folder = "change-set-${UUID.randomUUID()}"
        val first = File(root(context), "$folder/First.kt")
        val second = File(root(context), "$folder/Second.kt")
        first.parentFile?.mkdirs()
        first.writeText("old first")
        try {
            store.stageWrite("$folder/First.kt", "new first")
            store.stageWrite("$folder/Second.kt", "new second")
            assertEquals(2, store.list().size)
            assertEquals("old first" to "new first", store.preview("$folder/First.kt"))
            assertTrue(store.apply().contains("2 staged"))
            assertEquals("new first", first.readText())
            assertEquals("new second", second.readText())
            assertTrue(store.list().isEmpty())
        } finally {
            store.discard()
            first.delete()
            second.delete()
            first.parentFile?.delete()
        }
    }

    @Test
    fun validatesEveryOriginalBeforeApplyingAnyFile() {
        val context = context()
        val store = WorkspaceChangeSetStore(context)
        store.discard()
        val folder = "conflict-${UUID.randomUUID()}"
        val first = File(root(context), "$folder/a.txt")
        val second = File(root(context), "$folder/z.txt")
        first.parentFile?.mkdirs()
        first.writeText("original a")
        second.writeText("original z")
        try {
            store.stageWrite("$folder/a.txt", "proposed a")
            store.stageWrite("$folder/z.txt", "proposed z")
            second.writeText("changed externally")
            val result = runCatching { store.apply() }
            assertTrue(result.isFailure)
            assertEquals("original a", first.readText())
            assertEquals("changed externally", second.readText())
            assertEquals(2, store.list().size)
        } finally {
            store.discard()
            first.delete()
            second.delete()
            first.parentFile?.delete()
        }
    }

    @Test
    fun cancellingAStagedNewFileRemovesItFromTheChangeSet() {
        val store = WorkspaceChangeSetStore(context())
        store.discard()
        val path = "cancel-${UUID.randomUUID()}.txt"
        try {
            store.stageWrite(path, "not yet created")
            assertTrue(store.stageDelete(path).contains("Removed newly-created"))
            assertTrue(store.list().isEmpty())
            assertFalse(File(root(context()), path).exists())
        } finally {
            store.discard()
        }
    }
}
