package com.cndrih.oreshnik.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceCommandToolTest {
    @Test
    fun runPassesArgumentsToEmbeddedPython() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceCommandTool(context)
        val result = tool.execute(ToolRequest(mapOf(
            "action" to "run",
            "command" to "python3",
            "args" to JSONArray(listOf("-c", "print('ORESHNIK_COMMAND_ARGS_OK')")).toString()
        )))

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("ORESHNIK_COMMAND_ARGS_OK"))
    }

    @Test
    fun pipelinePassesArgumentsToEmbeddedPython() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceCommandTool(context)
        val steps = JSONArray().put(
            JSONObject()
                .put("command", "python3")
                .put("args", JSONArray(listOf("-c", "print('ORESHNIK_PIPELINE_ARGS_OK')")))
                .put("role", "verify")
        )
        val result = tool.execute(ToolRequest(mapOf(
            "action" to "pipeline",
            "command" to "runtime-doctor",
            "project" to "",
            "steps" to steps.toString()
        )))

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("ORESHNIK_PIPELINE_ARGS_OK"))
    }

    @Test
    fun capabilitiesAreAvailableWithoutRuntimeBootstrap() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tool = WorkspaceCommandTool(context)
        val result = tool.execute(ToolRequest(mapOf(
            "action" to "capabilities",
            "command" to "runtime-doctor"
        )))

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("Available commands on this device"))
    }
}
