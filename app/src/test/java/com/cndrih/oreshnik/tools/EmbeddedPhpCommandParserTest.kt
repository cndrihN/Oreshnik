package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedPhpCommandParserTest {
    @Test
    fun parsesVersionModulesAndInfoAliases() {
        assertEquals(
            EmbeddedPhpCommandPlan.Mode.VERSION,
            (EmbeddedPhpCommandParser.parse(listOf("-v")) as EmbeddedPhpCommandParseResult.Ready).plan.mode
        )
        assertEquals(
            EmbeddedPhpCommandPlan.Mode.MODULES,
            (EmbeddedPhpCommandParser.parse(listOf("--modules")) as EmbeddedPhpCommandParseResult.Ready).plan.mode
        )
        assertEquals(
            EmbeddedPhpCommandPlan.Mode.INFO,
            (EmbeddedPhpCommandParser.parse(listOf("-i")) as EmbeddedPhpCommandParseResult.Ready).plan.mode
        )
    }

    @Test
    fun acceptsExtendedInfoAndQuietFlagsBeforeInlineExecution() {
        val result = EmbeddedPhpCommandParser.parse(listOf("-e", "-q", "-r", "echo 1;", "arg"))
        assertTrue(result is EmbeddedPhpCommandParseResult.Ready)
        val plan = (result as EmbeddedPhpCommandParseResult.Ready).plan
        assertEquals(EmbeddedPhpCommandPlan.Mode.INLINE, plan.mode)
        assertEquals("echo 1;", plan.inlineCode)
        assertEquals(listOf("arg"), plan.scriptArguments)
    }

    @Test
    fun preservesArgumentsForFileAndExplicitFileForms() {
        val normal = (EmbeddedPhpCommandParser.parse(listOf("artisan", "list", "--help")) as EmbeddedPhpCommandParseResult.Ready).plan
        assertEquals("artisan", normal.scriptPath)
        assertEquals(listOf("list", "--help"), normal.scriptArguments)

        val explicit = (EmbeddedPhpCommandParser.parse(listOf("-f", "artisan", "migrate", "--force")) as EmbeddedPhpCommandParseResult.Ready).plan
        assertEquals("artisan", explicit.scriptPath)
        assertEquals(listOf("migrate", "--force"), explicit.scriptArguments)

        val afterSeparator = (EmbeddedPhpCommandParser.parse(listOf("--", "artisan", "route:list")) as EmbeddedPhpCommandParseResult.Ready).plan
        assertEquals("artisan", afterSeparator.scriptPath)
        assertEquals(listOf("route:list"), afterSeparator.scriptArguments)
    }

    @Test
    fun doesNotMisinterpretUnsupportedOptionsAsFileNames() {
        for (args in listOf(
            listOf("-c", "/custom/php.ini"),
            listOf("-c/custom/php.ini"),
            listOf("-d", "memory_limit=1G"),
            listOf("-dmemory_limit=1G"),
            listOf("-n"),
            listOf("--php-ini=/custom/php.ini")
        )) {
            val result = EmbeddedPhpCommandParser.parse(args)
            assertTrue(result is EmbeddedPhpCommandParseResult.Rejected)
            assertEquals("php_config_override_unsupported", (result as EmbeddedPhpCommandParseResult.Rejected).errorCode)
        }
    }

    @Test
    fun reportsUnsupportedOptionsAndServerModeExplicitly() {
        val unknown = EmbeddedPhpCommandParser.parse(listOf("-z"))
        assertEquals("php_option_unsupported", (unknown as EmbeddedPhpCommandParseResult.Rejected).errorCode)
        val server = EmbeddedPhpCommandParser.parse(listOf("-S127.0.0.1:8000"))
        assertEquals("php_server_mode_unsupported", (server as EmbeddedPhpCommandParseResult.Rejected).errorCode)
    }

    @Test
    fun rejectsMissingScriptAndInlineCode() {
        assertEquals("php_usage", (EmbeddedPhpCommandParser.parse(emptyList()) as EmbeddedPhpCommandParseResult.Rejected).errorCode)
        assertEquals("php_usage", (EmbeddedPhpCommandParser.parse(listOf("-e")) as EmbeddedPhpCommandParseResult.Rejected).errorCode)
        assertEquals("php_usage", (EmbeddedPhpCommandParser.parse(listOf("-r")) as EmbeddedPhpCommandParseResult.Rejected).errorCode)
    }
}
