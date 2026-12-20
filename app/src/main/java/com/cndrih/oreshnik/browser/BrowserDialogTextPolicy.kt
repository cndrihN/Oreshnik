package com.cndrih.oreshnik.browser

/** Bounds page-controlled text before displaying it in native WebView JavaScript dialogs. */
internal object BrowserDialogTextPolicy {
    const val MAX_DIALOG_TEXT_CHARS = 2_048

    fun display(value: String?): String {
        val text = value.orEmpty()
        return if (text.length <= MAX_DIALOG_TEXT_CHARS) text
        else text.take(MAX_DIALOG_TEXT_CHARS - 1) + "…"
    }

    fun promptDefault(value: String?): String =
        value.orEmpty().take(MAX_DIALOG_TEXT_CHARS)
}
