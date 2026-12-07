package com.cndrih.oreshnik.tools

import java.io.File

/**
 * Composer is PHP source executed by the in-process PHP embed runtime, not a standalone
 * executable. Availability must therefore be based on the native PHP runtime and readable
 * Composer source files, not File.canExecute() or shell PATH lookup.
 */
internal object EmbeddedPhpRuntimeAvailability {
    fun isPhpAvailable(runtimeRoot: File, nativeLibraryDirectory: File, sdkInt: Int): Boolean =
        sdkInt >= MINIMUM_ANDROID_API &&
            File(runtimeRoot, "php/php.ini").isFile &&
            File(nativeLibraryDirectory, "libphp.so").isFile &&
            File(nativeLibraryDirectory, "libnative-lib.so").isFile

    fun composerEntrypoint(runtimeRoot: File): File? =
        File(runtimeRoot, "composer/bin/composer").takeIf { it.isFile && it.canRead() }

    fun isComposerAvailable(runtimeRoot: File, nativeLibraryDirectory: File, sdkInt: Int): Boolean =
        isPhpAvailable(runtimeRoot, nativeLibraryDirectory, sdkInt) &&
            composerEntrypoint(runtimeRoot) != null &&
            File(runtimeRoot, "composer/vendor/autoload.php").let { it.isFile && it.canRead() }

    const val MINIMUM_ANDROID_API = 28
}
