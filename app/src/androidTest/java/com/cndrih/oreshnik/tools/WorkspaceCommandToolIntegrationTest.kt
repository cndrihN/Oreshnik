package com.cndrih.oreshnik.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class WorkspaceCommandToolIntegrationTest {
    @Test
    fun workspaceCommandRunExecutesInsideUbuntuAndExposesInstalledInventory() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ubuntu = ensureUbuntu(context)
        val access = WorkspaceFolderAccess(context)
        assertFalse(
            "This instrumentation test must not write temporary files to a user-linked external folder.",
            access.isExternalSelected
        )
        val project = File(access.root, ".oreshnik-command-integration-" + System.nanoTime()).apply { mkdirs() }

        try {
            val tool = WorkspaceCommandTool(context, access)
            val inventory = tool.availableCommands().toSet()
            assertTrue("Ubuntu Python must be included in the advertised command inventory.", "python3" in inventory)
            assertTrue("Ubuntu shell must be included in the advertised command inventory.", "bash" in inventory)

            val result = tool.execute(
                ToolRequest(
                    arguments = mapOf(
                        "action" to "run",
                        "project" to project.name,
                        "command" to "python3",
                        "args" to """["-c","import platform; print(platform.system() + '/' + platform.machine())"]""",
                        "timeout_seconds" to "30"
                    )
                )
            )

            assertTrue("The real WorkspaceCommandTool adapter failed: \${result.output}", result.success)
            assertTrue("The command did not execute in Linux ARM64 Ubuntu: \${result.output}", result.output.contains("Linux/aarch64"))
            assertTrue("The command runner did not report a successful exit: \${result.output}", result.output.contains("Exit code: 0"))
            assertTrue("The bundled Ubuntu rootfs should remain ready after the command.", ubuntu.isInstalled())
        } finally {
            project.deleteRecursively()
        }
    }

    @Test
    fun workspaceCommandPipelineHandsOffOutputInsideUbuntuAndVerifiesRecovery() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ubuntu = ensureUbuntu(context)
        val access = WorkspaceFolderAccess(context)
        assertFalse(
            "This instrumentation test must not write temporary files to a user-linked external folder.",
            access.isExternalSelected
        )
        val project = File(access.root, ".oreshnik-pipeline-integration-" + System.nanoTime()).apply { mkdirs() }
        val guestTmp = File(ubuntu.rootfs, "tmp")

        try {
            val steps = JSONArray()
                .put(
                    JSONObject()
                        .put("command", "python3")
                        .put(
                            "args",
                            JSONArray()
                                .put("-c")
                                .put("import sys; print('pipeline-first-step-marker'); sys.exit(7)")
                        )
                        .put("role", "run")
                        .put("label", "controlled first-step failure")
                        .put("continue_on_error", true)
                )
                .put(
                    JSONObject()
                        .put("command", "python3")
                        .put(
                            "args",
                            JSONArray()
                                .put("-c")
                                .put(
                                    "import os, pathlib, sys; p=os.environ.get('ORESHNIK_PREVIOUS_OUTPUT_FILE', ''); data=pathlib.Path(p).read_text() if p else ''; ok=p.startswith('/tmp/oreshnik-pipeline-') and 'pipeline-first-step-marker' in data; print('pipeline-output-handoff-ok' if ok else 'pipeline-output-handoff-failed'); raise SystemExit(0 if ok else 11)"
                                )
                        )
                        .put("role", "verify")
                        .put("label", "verify guest-side output handoff")
                        .put("recovers_previous_failures", true)
                )

            val result = WorkspaceCommandTool(context, access).execute(
                ToolRequest(
                    arguments = mapOf(
                        "action" to "pipeline",
                        "project" to project.name,
                        "steps" to steps.toString(),
                        "timeout_seconds" to "30"
                    )
                )
            )

            assertTrue("The pipeline failed to hand off output and verify recovery: \${result.output}", result.success)
            assertTrue("The second step did not read the first step's output from inside Ubuntu: \${result.output}",
                result.output.contains("pipeline-output-handoff-ok"))
            assertTrue("A successful verification should explicitly recover the prior failed step: \${result.output}",
                result.output.contains("Pipeline recovered from an earlier failure"))
            assertTrue(
                "Temporary pipeline handoff files must be removed after completion.",
                guestTmp.listFiles().orEmpty().none { it.name.startsWith("oreshnik-pipeline-") }
            )
        } finally {
            project.deleteRecursively()
        }
    }

    @Test
    fun workspaceCommandRejectsProjectPathsOutsideSelectedWorkspace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val access = WorkspaceFolderAccess(context)
        assertFalse(
            "This instrumentation test must not operate on a user-linked external folder.",
            access.isExternalSelected
        )

        val result = WorkspaceCommandTool(context, access).execute(
            ToolRequest(
                arguments = mapOf(
                    "action" to "run",
                    "project" to "../..",
                    "command" to "python3",
                    "args" to """["-c","print('must-not-run')"]""",
                    "timeout_seconds" to "5"
                )
            )
        )

        assertFalse("A workspace path traversal request must be rejected.", result.success)
        assertEquals("invalid_arguments", result.errorCode)
        assertFalse("The rejected command must not execute.", result.output.contains("must-not-run"))
    }

    private fun ensureUbuntu(context: Context): UbuntuRuntimeManager {
        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue(
            "Install the XAPK containing the Ubuntu OBB before running WorkspaceCommandTool integration tests.",
            ubuntu.isBundledPayloadPresent()
        )
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu userspace did not become ready for WorkspaceCommandTool execution.", ubuntu.isInstalled())
        return ubuntu
    }
}
