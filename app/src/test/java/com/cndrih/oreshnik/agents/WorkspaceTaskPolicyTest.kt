package com.cndrih.oreshnik.agents

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTaskPolicyTest {
    @Test
    fun projectCreationAndLargeEngineeringTasksRequireSwarm() {
        listOf(
            "Create a new Android app from scratch.",
            "Build app from these requirements.",
            "Clone this repository and build the application.",
            "Clone this repo and compile its source.",
            "Build a website with a backend and frontend.",
            "Create a website for my store.",
            "Decompile this APK and inspect its source.",
            "Decompile the app and compile a modified APK.",
            "Compile the C++ project and package a release.",
            "Refactor the entire project and migrate the database."
        ).forEach { request ->
            assertTrue(request, WorkspaceTaskPolicy.requiresSwarm(request))
        }
    }

    @Test
    fun ordinaryQuestionsAndSingleSmallEditsDoNotRequireSwarm() {
        assertFalse(WorkspaceTaskPolicy.requiresSwarm("What does this Kotlin function do?"))
        assertFalse(WorkspaceTaskPolicy.requiresSwarm("Change the title text in this one screen."))
        assertFalse(WorkspaceTaskPolicy.requiresSwarm("List the files in my workspace."))
    }

    @Test
    fun readOnlyDiscoveryCanRunBeforeTheRequiredSwarm() {
        assertFalse(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_files", mapOf("action" to "list")
        ))
        assertFalse(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_files", mapOf("action" to "read", "path" to "README.md")
        ))
        assertFalse(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_run", mapOf("command" to "rg", "args" to """["-n","TODO","."]""")
        ))
        assertFalse(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_run", mapOf("command" to "git", "args" to """["status","--short"]""")
        ))
    }

    @Test
    fun browserDeviceAndRootMutationsRequireSwarmFirst() {
        listOf("click", "fill_field", "submit_form", "sign_in", "download").forEach { action ->
            assertTrue(action, WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
                "browser_use", mapOf("action" to action)
            ))
        }
        listOf("screenshot", "inspect", "extract_page").forEach { action ->
            assertFalse(action, WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
                "browser_use", mapOf("action" to action)
            ))
        }
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "root_shell", mapOf("command" to "mkdir /data/local/tmp")
        ))
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "device_use", mapOf("action" to "tap", "x" to "10", "y" to "20")
        ))
        assertFalse(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "device_use", mapOf("action" to "screenshot")
        ))
    }

    @Test
    fun readOnlyGitAndFindCallsAreSeparatedFromMutatingVariants() {
        assertFalse(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_run", mapOf("command" to "git", "args" to """["branch","--list"]""")
        ))
        assertFalse(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_run", mapOf("command" to "git", "args" to """["remote","-v"]""")
        ))
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_run", mapOf("command" to "git", "args" to """["branch","-D","old"]""")
        ))
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_run", mapOf("command" to "git", "args" to """["remote","add","origin","https://example.org/repo"]""")
        ))
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_run", mapOf("command" to "find", "args" to """[".","-delete"]""")
        ))
    }

    @Test
    fun projectMutationsAndBuildOperationsRequireSwarmFirst() {
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_files", mapOf("action" to "write", "path" to "app/src/Main.kt")
        ))
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_run", mapOf("command" to "git", "args" to """["clone","https://github.com/example/project"]""")
        ))
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_command_pipeline", mapOf("steps" to "[]")
        ))
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_build", mapOf("task" to "assembleDebug")
        ))
        assertTrue(WorkspaceTaskPolicy.requiresSwarmBeforeWorkspaceExecution(
            "workspace_tool_install", mapOf("name" to "ripgrep")
        ))
    }
}
