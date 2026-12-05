package com.cndrih.oreshnik.mcp

import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide per-account gate for OAuth refresh-token rotation.
 * This is shared across MainActivity instances, including Activity recreation.
 */
internal object McpTokenRefreshGate {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> withAccountLock(accountId: String, block: suspend () -> T): T {
        require(accountId.isNotBlank()) { "MCP account ID cannot be blank." }
        val mutex = locks.computeIfAbsent(accountId) { Mutex() }
        mutex.lock()
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }
}
