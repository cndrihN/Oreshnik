package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceUseResultPolicyTest {
    @Test
    fun validationAndGestureFailuresNeverReportSuccess() {
        val failures = listOf(
            "No focused text input. Read the screen tree first.",
            "No matching or scrollable element was found.",
            "Tap was cancelled by Android.",
            "The tap action requires x and y screen-pixel coordinates.",
            "The selected element rejected scrolling.",
            "The selected node is not clickable or Android rejected the click.",
            "Unsupported Device Use action: unknown"
        )
        failures.forEach { output ->
            assertFalse(output, DeviceUseResultPolicy.isSuccessful("tap", output))
            assertFalse(output, DeviceUseResultPolicy.isSuccessful("type_text", output))
            assertFalse(output, DeviceUseResultPolicy.isSuccessful("scroll", output))
        }
    }

    @Test
    fun onlyDocumentedPositiveResultsAreAccepted() {
        assertTrue(DeviceUseResultPolicy.isSuccessful("tap", "Tap completed."))
        assertTrue(DeviceUseResultPolicy.isSuccessful("swipe", "Swipe completed."))
        assertTrue(DeviceUseResultPolicy.isSuccessful("back", "Back action completed."))
        assertTrue(DeviceUseResultPolicy.isSuccessful("scroll", "Scroll action completed."))
        assertTrue(DeviceUseResultPolicy.isSuccessful("type_text", "Text entered into the focused input (4 characters)."))
        assertTrue(DeviceUseResultPolicy.isSuccessful("click_node", "Clicked node with the arrow pointer: class=Button"))
        assertFalse(DeviceUseResultPolicy.isSuccessful("tap", "Tap action completed but was cancelled."))
        assertFalse(DeviceUseResultPolicy.isSuccessful("unknown", "Done"))
    }
}
