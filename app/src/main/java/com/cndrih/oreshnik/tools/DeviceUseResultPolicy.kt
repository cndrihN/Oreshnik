package com.cndrih.oreshnik.tools

/**
 * AccessibilityService returns human-readable text, so success must be classified by the
 * requested action and its documented positive result. Unknown strings are failures by default.
 */
internal object DeviceUseResultPolicy {
    fun isSuccessful(action: String, output: String): Boolean {
        val value = output.trim()
        if (value.isEmpty()) return false
        return when (action.trim().lowercase()) {
            "launch_app" ->
                value.startsWith("Opened ") ||
                    (value.startsWith("The launcher did not expose a visible ") && value.contains("Opened it with Android's direct launch intent"))
            "back" -> value == "Back action completed."
            "tap" -> value == "Tap completed."
            "swipe" -> value == "Swipe completed."
            "type_text" -> value.startsWith("Text entered into the focused input (")
            "scroll" -> value == "Scroll action completed."
            "read_tree" -> value.startsWith("Foreground accessibility tree (")
            "find_node" -> value.startsWith("class=")
            "click_node" -> value.startsWith("Clicked node with the arrow pointer:")
            "long_click_node" -> value.startsWith("Long-pressed node with the arrow pointer:")
            "set_node_text" -> value.startsWith("Updated editable node (")
            else -> false
        }
    }
}
