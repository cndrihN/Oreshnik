package com.cndrih.oreshnik.tools

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.fail
import org.junit.Test

class WorkspaceCommandInputTest {
    @Test
    fun encodesStandardInputAsUtf8() {
        val source = "print('héllo')\n"
        assertArrayEquals(source.toByteArray(Charsets.UTF_8), WorkspaceCommandInput.encode(source))
    }

    @Test
    fun acceptsEmptyInput() {
        assertArrayEquals(ByteArray(0), WorkspaceCommandInput.encode(null))
        assertArrayEquals(ByteArray(0), WorkspaceCommandInput.encode(""))
    }

    @Test
    fun rejectsInputLargerThanOneMiB() {
        try {
            WorkspaceCommandInput.encode("x".repeat(WorkspaceCommandInput.MAX_STDIN_BYTES + 1))
            fail("Oversized standard input should be rejected.")
        } catch (expected: IllegalArgumentException) {
            // Expected: the tool input is bounded before a child process starts.
        }
    }
}
