package com.cndrih.oreshnik.tools

/** Success classification for root-shell Device Use. RootAccessManager throws on a non-zero shell
 * exit; the allowlist also rejects commands which exit zero but print an Android-side error. */
internal object RootDeviceUseResultPolicy {
    fun fingerMovesDown(direction: String?): Boolean =
        direction?.trim()?.lowercase() in setOf("up", "backward")

    fun isSuccessful(action: String, output: String): Boolean {
        val value = output.trim()
        if (value.isEmpty() || value.contains("[ROOT OUTPUT TRUNCATED]")) return false
        val lower = value.lowercase()
        if (listOf(
                "error:", "failed", "cancelled", "canceled", "not found",
                "no activities found", "no such", "permission denied",
                "requires ", "unable to", "not available", "no active window",
                "no node matched", "could not read"
            ).any { lower.contains(it) }) return false
        return when (action.trim().lowercase()) {
            "launch_app" -> value.contains("Launched ")
            "read_tree" -> value.startsWith("uiautomator hierarchy summary (")
            "find_node" -> value.startsWith("Matching UI node:")
            "back", "tap", "swipe", "type_text", "scroll" ->
                value == "Command completed successfully (no output)." ||
                    value.startsWith("Command completed successfully")
            else -> false
        }
    }
}
