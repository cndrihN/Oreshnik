package com.cndrih.oreshnik.agents

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTaskPolicyTest {
    @Test
    fun projectCreationAndLargeEngineeringTasksRequireSwarm() {
        listOf(
            "Create a new Android app from scratch.",
            "Clone this repository and build the application.",
            "Build a website with a backend and frontend.",
            "Decompile this APK and inspect its source.",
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
