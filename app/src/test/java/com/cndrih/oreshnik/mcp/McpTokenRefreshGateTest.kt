package com.cndrih.oreshnik.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test

class McpTokenRefreshGateTest {
    @Test
    fun serializesConcurrentRefreshesForTheSameAccountAcrossCoroutines() = runBlocking {
        val active = AtomicInteger()
        val maximumConcurrent = AtomicInteger()

        coroutineScope {
            repeat(16) {
                launch(Dispatchers.Default) {
                    McpTokenRefreshGate.withAccountLock("same-account") {
                        val current = active.incrementAndGet()
                        maximumConcurrent.updateAndGet { observed -> maxOf(observed, current) }
                        delay(15)
                        active.decrementAndGet()
                    }
                }
            }
        }

        assertEquals(1, maximumConcurrent.get())
        assertEquals(0, active.get())
    }
}
