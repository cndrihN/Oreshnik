package com.cndrih.oreshnik.data

import java.util.concurrent.atomic.AtomicLong

/**
 * Identifies the newest asynchronous UI request.
 *
 * Fast repeated navigation/search actions can finish out of order when Room is busy. A caller
 * applies a result only while its ticket remains current, so an older read cannot replace a
 * newer session selection or recent-list refresh.
 */
internal class LatestRequestGate {
    private val generation = AtomicLong(0L)

    fun begin(): Long = generation.incrementAndGet()

    fun isCurrent(ticket: Long): Boolean = ticket == generation.get()
}
