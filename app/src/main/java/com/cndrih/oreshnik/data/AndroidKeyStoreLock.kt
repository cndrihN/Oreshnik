package com.cndrih.oreshnik.data

/** One monitor for all components that initialize Android Keystore AES keys. */
internal object AndroidKeyStoreLock {
    val monitor: Any = Any()
}
