package com.cndrih.oreshnik.browser

/** Positive-result allowlist for stateful browser actions; error-looking text never defaults to success. */
internal object BrowserActionResultPolicy {
    fun isSuccessful(action: String, output: String): Boolean {
        val value = output.trim()
        if (value.isEmpty()) return false
        return when (action.trim().lowercase()) {
            "open", "navigate" -> value.startsWith("Opened website")
            "back" -> value == "Back"
            "forward" -> value == "Forward"
            "reload" -> value == "Reloaded"
            "new_tab" -> value == "New tab opened"
            "close_tab" -> value == "Tab closed"
            "switch_tab" -> value.startsWith("Switched to tab ")
            "find" -> value == "Search requested"
            "click", "tap" -> value.startsWith("Tapped the browser page at (")
            else -> !value.startsWith("Unsupported browser action") &&
                !value.startsWith("No active browser tab") &&
                value != "URL required" &&
                value != "No previous page" &&
                value.startsWith("Browser ")
        }
    }
}
