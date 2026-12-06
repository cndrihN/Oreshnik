package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileInspectionArgumentsTest {
    @Test
    fun bareCommandAndHelpReturnUsageInsteadOfMissingFileErrors() {
        assertEquals(true, FileInspectionArguments.informationalOutput(emptyList())?.startsWith("Usage: file"))
        assertEquals(true, FileInspectionArguments.informationalOutput(listOf("--help"))?.startsWith("Usage: file"))
    }

    @Test
    fun versionFlagsReturnBuiltInVersionInformation() {
        listOf("-V", "-v", "--version", "-version").forEach {
            assertEquals(true, FileInspectionArguments.informationalOutput(listOf(it))?.contains("version"))
        }
    }

    @Test
    fun pathsAreNotMistakenForOptions() {
        assertNull(FileInspectionArguments.informationalOutput(listOf("app.apk")))
        assertEquals(emptyList<String>(), FileInspectionArguments.unsupportedOptions(listOf("app.apk")))
    }

    @Test
    fun unknownOptionsAreReportedAsOptions() {
        assertEquals(listOf("--unknown"), FileInspectionArguments.unsupportedOptions(listOf("--unknown")))
    }
}
