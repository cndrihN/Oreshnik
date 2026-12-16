package com.cndrih.oreshnik.tools

import android.content.Context
import android.net.Uri
import java.io.IOException

/**
 * Backwards-compatible entry point for first-run setup.
 *
 * All Linux tools and language runtimes now live in the Ubuntu PRoot rootfs.
 * This class deliberately no longer extracts separate Android/Bionic bundles.
 */
class WorkspaceRuntimeInstaller(context: Context) {
    private val ubuntu = UbuntuRuntimeManager(context.applicationContext)

    fun installBundled(onProgress: ((String, Int, Int, Long) -> Unit)? = null): String =
        RuntimeInstallLock.withLock {
            ubuntu.installBundled(onProgress)
        }

    fun exportDecompilerArchive(destination: Uri) {
        throw IOException("Separate Android decompiler archives are retired. JADX, Apktool, Java and Smali are managed inside the Ubuntu Linux runtime.")
    }

    fun importDecompilerArchive(
        source: Uri,
        onProgress: ((String, Int, Int, Long) -> Unit)? = null
    ): String {
        throw IOException("Separate Android decompiler archives are no longer supported. Prepare the Ubuntu Linux runtime from Settings instead.")
    }
}
