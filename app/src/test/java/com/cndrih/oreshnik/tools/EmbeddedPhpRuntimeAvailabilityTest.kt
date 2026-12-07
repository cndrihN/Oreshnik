package com.cndrih.oreshnik.tools

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EmbeddedPhpRuntimeAvailabilityTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun phpRequiresSupportedApiIniAndBothNativeLibraries() {
        val root = temporaryFolder.newFolder("runtimes")
        val native = temporaryFolder.newFolder("native")
        File(root, "php").mkdirs()
        File(root, "php/php.ini").writeText("date.timezone=UTC")
        File(native, "libphp.so").writeText("php")
        assertFalse(EmbeddedPhpRuntimeAvailability.isPhpAvailable(root, native, 34))

        File(native, "libnative-lib.so").writeText("jni")
        assertFalse(EmbeddedPhpRuntimeAvailability.isPhpAvailable(root, native, 27))
        assertTrue(EmbeddedPhpRuntimeAvailability.isPhpAvailable(root, native, 34))
    }

    @Test
    fun composerIsReadableEmbeddedSourceAndDoesNotNeedExecutableBit() {
        val root = temporaryFolder.newFolder("runtimes")
        val native = temporaryFolder.newFolder("native")
        File(root, "php").mkdirs()
        File(root, "php/php.ini").writeText("date.timezone=UTC")
        File(native, "libphp.so").writeText("php")
        File(native, "libnative-lib.so").writeText("jni")
        val entrypoint = File(root, "composer/bin/composer").apply {
            parentFile?.mkdirs()
            writeText("<?php echo 'Composer';")
            setReadable(true, false)
            setExecutable(false, false)
        }
        File(root, "composer/vendor/autoload.php").apply {
            parentFile?.mkdirs()
            writeText("<?php")
        }

        assertNotNull(EmbeddedPhpRuntimeAvailability.composerEntrypoint(root))
        assertFalse(entrypoint.canExecute())
        assertTrue(EmbeddedPhpRuntimeAvailability.isComposerAvailable(root, native, 34))
    }

    @Test
    fun composerRequiresItsAutoloaderAndEmbeddedPhpRuntime() {
        val root = temporaryFolder.newFolder("runtimes")
        val native = temporaryFolder.newFolder("native")
        File(root, "php").mkdirs()
        File(root, "php/php.ini").writeText("date.timezone=UTC")
        File(native, "libphp.so").writeText("php")
        File(native, "libnative-lib.so").writeText("jni")
        File(root, "composer/bin/composer").apply {
            parentFile?.mkdirs()
            writeText("<?php")
            setReadable(true, false)
        }

        assertNull(EmbeddedPhpRuntimeAvailability.composerEntrypoint(File(temporaryFolder.root, "missing")))
        assertFalse(EmbeddedPhpRuntimeAvailability.isComposerAvailable(root, native, 34))
        File(root, "composer/vendor/autoload.php").apply {
            parentFile?.mkdirs()
            writeText("<?php")
        }
        File(native, "libphp.so").delete()
        assertFalse(EmbeddedPhpRuntimeAvailability.isComposerAvailable(root, native, 34))
    }
}
