package com.cndrih.oreshnik.tools

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceRuntimeInstallerTest {
    @Test
    fun reportsOptionalNetworkBinariesMissingExecutePermission() {
        val directory = Files.createTempDirectory("oreshnik-network-bin").toFile()
        try {
            val openssl = File(directory, "openssl").apply { writeText("binary-placeholder") }
            val xxd = File(directory, "xxd").apply { writeText("binary-placeholder") }
            openssl.setExecutable(true, false)
            openssl.setExecutable(false, false)
            xxd.setExecutable(true, false)

            assertEquals(listOf("openssl"), missingExecutableNetworkFiles(directory))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun treatsMissingOrUnreadableNetworkDirectoryAsNotReady() {
        val missing = File(System.getProperty("java.io.tmpdir"), "oreshnik-no-network-bin-${System.nanoTime()}")
        assertEquals(listOf("<missing-network-bin>"), missingExecutableNetworkFiles(missing))
    }

    @Test
    fun acceptsDirectoryWhenAllFilesAreExecutable() {
        val directory = Files.createTempDirectory("oreshnik-network-bin-ready").toFile()
        try {
            val ssh = File(directory, "ssh").apply { writeText("binary-placeholder") }
            val openssl = File(directory, "openssl").apply { writeText("binary-placeholder") }
            assertTrue(ssh.setExecutable(true, false))
            assertTrue(openssl.setExecutable(true, false))

            assertTrue(missingExecutableNetworkFiles(directory).isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }
}
