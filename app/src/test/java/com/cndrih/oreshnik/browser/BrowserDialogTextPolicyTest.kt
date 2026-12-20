package com.cndrih.oreshnik.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserDialogTextPolicyTest {
    @Test
    fun displayPreservesShortAndNullText() {
        assertEquals("", BrowserDialogTextPolicy.display(null))
        assertEquals("A page says hello.", BrowserDialogTextPolicy.display("A page says hello."))
    }

    @Test
    fun displayTruncatesLongTextToTheDialogLimit() {
        val displayed = BrowserDialogTextPolicy.display("x".repeat(BrowserDialogTextPolicy.MAX_DIALOG_TEXT_CHARS + 500))
        assertEquals(BrowserDialogTextPolicy.MAX_DIALOG_TEXT_CHARS, displayed.length)
        assertTrue(displayed.endsWith("…"))
        assertEquals("x".repeat(BrowserDialogTextPolicy.MAX_DIALOG_TEXT_CHARS - 1), displayed.dropLast(1))
    }

    @Test
    fun promptDefaultIsAlsoBounded() {
        assertEquals(
            BrowserDialogTextPolicy.MAX_DIALOG_TEXT_CHARS,
            BrowserDialogTextPolicy.promptDefault("p".repeat(BrowserDialogTextPolicy.MAX_DIALOG_TEXT_CHARS + 20)).length
        )
    }
}
