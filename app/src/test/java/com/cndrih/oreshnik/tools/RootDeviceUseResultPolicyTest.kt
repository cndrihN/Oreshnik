package com.cndrih.oreshnik.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootDeviceUseResultPolicyTest {
    @Test
    fun rootInputActionsRejectAndroidSideErrorsDespiteZeroShellExit() {
        listOf(
            "Error: no focused text input",
            "Tap was cancelled",
            "No matching or scrollable element",
            "input: requires x and y",
            "No activities found to run, monkey aborted",
            "[ROOT OUTPUT TRUNCATED at 2097152 characters]"
        ).forEach { output ->
            assertFalse(output, RootDeviceUseResultPolicy.isSuccessful("tap", output))
        }
    }

    @Test
    fun rootActionsAcceptOnlyTheirExpectedPositiveOutput() {
        val noOutput = "Command completed successfully (no output)."
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("back", noOutput))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("tap", noOutput))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("swipe", noOutput))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("type_text", noOutput))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("scroll", noOutput))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("launch_app", "Events injected: 1\nLaunched Notes (com.example.notes)."))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("read_tree", "uiautomator hierarchy summary (2 nodes):\nclass=Root"))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("find_node", "Matching UI node:\nclass=Button"))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("find_node", "Matching UI node:\ntext=Not found"))
        assertTrue(RootDeviceUseResultPolicy.isSuccessful("read_tree", "uiautomator hierarchy summary (1 nodes):\ntext=Error: this is a UI label"))
        assertFalse(RootDeviceUseResultPolicy.isSuccessful("read_tree", "Could not read hierarchy"))
        assertFalse(RootDeviceUseResultPolicy.isSuccessful("find_node", "No node matched selector"))
    }

    @Test
    fun rootScrollFingerDirectionMatchesAccessibilityScrollActions() {
        assertTrue(RootDeviceUseResultPolicy.fingerMovesDown("up"))
        assertTrue(RootDeviceUseResultPolicy.fingerMovesDown("backward"))
        assertFalse(RootDeviceUseResultPolicy.fingerMovesDown("down"))
        assertFalse(RootDeviceUseResultPolicy.fingerMovesDown("forward"))
        // Accessibility defaults to ACTION_SCROLL_FORWARD; root defaults to a finger swipe up.
        assertFalse(RootDeviceUseResultPolicy.fingerMovesDown(null))
        assertFalse(RootDeviceUseResultPolicy.fingerMovesDown(""))
    }
}
