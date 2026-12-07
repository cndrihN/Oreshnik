package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class RuntimeInstallLockTest {
    @Test
    fun serializesConcurrentInstallMutations() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val active = AtomicInteger(0)
        val maximum = AtomicInteger(0)

        val first = thread {
            RuntimeInstallLock.withLock {
                val current = active.incrementAndGet()
                maximum.updateAndGet { maxOf(it, current) }
                firstEntered.countDown()
                releaseFirst.await(2, TimeUnit.SECONDS)
                active.decrementAndGet()
            }
        }
        assertTrue(firstEntered.await(2, TimeUnit.SECONDS))

        val second = thread {
            RuntimeInstallLock.withLock {
                val current = active.incrementAndGet()
                maximum.updateAndGet { maxOf(it, current) }
                secondEntered.countDown()
                active.decrementAndGet()
            }
        }

        assertEquals(false, secondEntered.await(100, TimeUnit.MILLISECONDS))
        releaseFirst.countDown()
        first.join(2_000)
        second.join(2_000)
        assertTrue(secondEntered.await(2, TimeUnit.SECONDS))
        assertEquals(1, maximum.get())
        assertEquals(false, first.isAlive)
        assertEquals(false, second.isAlive)
    }
}
