package com.cndrih.oreshnik.skills

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentMemoryStoreTest {
    @Test
    fun memoryIsIsolatedPerAgentAndCanBeCleared() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AgentMemoryStore(context)
        store.clear("memory-test-a")
        store.clear("memory-test-b")
        store.save("memory-test-a", "Project uses Kotlin.")
        store.save("memory-test-b", "Project uses Swift.")
        val persisted = context.getSharedPreferences("agent_memory_v1", Context.MODE_PRIVATE)
            .getString("memory_memory-test-a", "").orEmpty()
        assertEquals(false, persisted.contains("Project uses Kotlin"))
        assertEquals("Project uses Kotlin.", store.read("memory-test-a"))
        assertEquals("Project uses Swift.", store.read("memory-test-b"))
        store.clear("memory-test-a")
        assertEquals("", store.read("memory-test-a"))
        assertEquals("Project uses Swift.", store.read("memory-test-b"))
        store.clear("memory-test-b")
    }

    @Test
    fun memoryRejectsOversizedContent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AgentMemoryStore(context)
        assertThrows(IllegalArgumentException::class.java) {
            store.save("memory-test-limit", "x".repeat(AgentMemoryStore.MAX_CHARS + 1))
        }
        store.clear("memory-test-limit")
    }
}
