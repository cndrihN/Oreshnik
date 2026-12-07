package com.cndrih.oreshnik.tools

/** Serializes mutations to shared runtime destinations across installer instances and entry points. */
internal object RuntimeInstallLock {
    private val monitor = Any()

    fun <T> withLock(action: () -> T): T = synchronized(monitor, action)
}
