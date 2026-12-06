package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyWorkspaceCommandAdapterTest {
    @Test
    fun recoversTheExactLegacySearchShapeFromTheDiagnosticScreenshot() {
        val command = LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
            listOf("-n", "shadow", "resources/views/home.blade.php"),
            setOf("rg", "grep")
        )

        assertEquals("rg", command)
    }

    @Test
    fun fallsBackToBuiltinGrepWhenRipgrepIsUnavailable() {
        val command = LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
            listOf("-n", "shadow", "resources/views/home.blade.php"),
            setOf("grep")
        )

        assertEquals("grep", command)
    }

    @Test
    fun acceptsMultipleKnownReadOnlySearchFlags() {
        val command = LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
            listOf("-n", "-i", "-F", "shadow", "resources/views"),
            setOf("rg")
        )

        assertEquals("rg", command)
    }

    @Test
    fun doesNotGuessWhenThereIsNoSearchFlagOrNoPatternAndTarget() {
        assertNull(
            LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
                listOf("shadow", "resources/views/home.blade.php"),
                setOf("rg", "grep")
            )
        )
        assertNull(
            LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
                listOf("-n", "shadow"),
                setOf("rg", "grep")
            )
        )
    }

    @Test
    fun doesNotInferWhenNoSearchExecutableIsEnabled() {
        assertNull(
            LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
                listOf("-n", "shadow", "resources/views/home.blade.php"),
                emptySet()
            )
        )
    }


    @Test
    fun treatsRipgrepExitCodeOneAsACompletedNoMatchSearch() {
        assertEquals(true, LegacyWorkspaceCommandAdapter.isSuccessfulExit("rg", 1))
        assertEquals(true, LegacyWorkspaceCommandAdapter.isSuccessfulExit("rg", 0))
        assertEquals(false, LegacyWorkspaceCommandAdapter.isSuccessfulExit("rg", 2))
        assertEquals(false, LegacyWorkspaceCommandAdapter.isSuccessfulExit("php", 1))
    }

    @Test
    fun rejectsUnknownFlagsInsteadOfGuessingAnExecutable() {
        assertNull(
            LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
                listOf("--output", "report.txt", "shadow", "resources/views"),
                setOf("rg", "grep", "php")
            )
        )
    }

    @Test
    fun onlyFallsBackToEmbeddedGrepForFlagsThatItsParserSupports() {
        assertEquals(
            "grep",
            LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
                listOf("-n", "shadow", "resources/views/home.blade.php"),
                setOf("grep")
            )
        )
        assertNull(
            LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
                listOf("-w", "shadow", "resources/views/home.blade.php"),
                setOf("grep")
            )
        )
        assertEquals(
            "rg",
            LegacyWorkspaceCommandAdapter.inferReadOnlySearchCommand(
                listOf("-w", "shadow", "resources/views/home.blade.php"),
                setOf("rg", "grep")
            )
        )
    }
}
