package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceCommandToolBindingTest {
    @Test
    fun directCommandAliasSetsRunActionAndPreservesCommandArguments() {
        val arguments = linkedMapOf(
            "command" to "python3",
            "args" to """["-c","print('ok')"]""",
            "project" to "sample-app"
        )

        WorkspaceCommandToolBinding.applyExposedAction("workspace_command_run", arguments)

        assertEquals("run", arguments["action"])
        assertEquals("python3", arguments["command"])
        assertEquals("""["-c","print('ok')"]""", arguments["args"])
        assertEquals("sample-app", arguments["project"])
    }

    @Test
    fun pipelineAliasSetsPipelineActionAndPreservesSteps() {
        val steps = """[{"command":"python3","args":["-c","print('ok')"]}]"""
        val arguments = linkedMapOf("steps" to steps, "project" to "sample-app")

        WorkspaceCommandToolBinding.applyExposedAction("workspace_command_pipeline", arguments)

        assertEquals("pipeline", arguments["action"])
        assertEquals(steps, arguments["steps"])
        assertEquals("sample-app", arguments["project"])
    }

    @Test
    fun exposedAliasOverridesConflictingModelSuppliedAction() {
        val direct = linkedMapOf("action" to "preview_stop", "command" to "pwd", "args" to "[]")
        val pipeline = linkedMapOf("action" to "run", "steps" to """[{"command":"pwd","args":[]}]""")

        WorkspaceCommandToolBinding.applyExposedAction("workspace_command_run", direct)
        WorkspaceCommandToolBinding.applyExposedAction("workspace_command_pipeline", pipeline)

        assertEquals("run", direct["action"])
        assertEquals("pipeline", pipeline["action"])
    }

    @Test
    fun directAndPipelineAliasesReachTheCorrectApprovalPolicy() {
        val direct = linkedMapOf(
            "command" to "apt-get",
            "args" to """["purge","legacy-package"]"""
        )
        val pipeline = linkedMapOf(
            "steps" to """[{"command":"apt-get","args":["purge","legacy-package"]}]"""
        )

        WorkspaceCommandToolBinding.applyExposedAction("workspace_command_run", direct)
        WorkspaceCommandToolBinding.applyExposedAction("workspace_command_pipeline", pipeline)

        assertTrue(LocalToolApprovalPolicy.shouldPrompt(
            "workspace_command", direct, unrestricted = true, askEveryCall = false
        ))
        assertTrue(LocalToolApprovalPolicy.shouldPrompt(
            "workspace_command", pipeline, unrestricted = true, askEveryCall = false
        ))
    }

    @Test
    fun nonCommandToolsAreNotChanged() {
        val preview = linkedMapOf("action" to "preview_status", "project" to "sample-app")
        val original = preview.toMap()

        WorkspaceCommandToolBinding.applyExposedAction("workspace_preview_control", preview)

        assertEquals(original, preview)
        assertFalse(preview.containsKey("command"))
    }
}
