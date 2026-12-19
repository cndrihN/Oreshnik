package com.cndrih.oreshnik

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cndrih.oreshnik.agents.AgentProfile
import com.cndrih.oreshnik.agents.AgentProfileStore
import com.cndrih.oreshnik.agents.WorkspaceTaskPolicy
import com.cndrih.oreshnik.data.AgentPreferences
import com.cndrih.oreshnik.data.ApiKeyVault
import com.cndrih.oreshnik.data.ProviderProfile
import com.cndrih.oreshnik.data.ProviderProfileStore
import com.cndrih.oreshnik.data.TaskRun
import com.cndrih.oreshnik.tools.ToolPermissionStore
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Live provider-to-tool integration through Oreshnik's real Chat agent loop.
 *
 * The workflow stages a short-lived JSON config file in the app-private files directory.
 * This test immediately reads and deletes that file, then stores the API key only in
 * ApiKeyVault (Android Keystore AES-GCM). The key is never written to logs, task history,
 * assertions, screenshots or test artifacts.
 */
@RunWith(AndroidJUnit4::class)
class NvidiaWorkspaceAgentEndToEndTest {

    private data class ModelCase(
        val name: String,
        val profileId: String,
        val modelId: String
    )

    @Test
    fun bothNvidiaModelsCallChatWorkspaceCommandsAndReceiveRealUbuntuResults() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("The CI config must be read from the Oreshnik app package.", "com.cndrih.oreshnik", context.packageName)

        val configFile = File(context.filesDir, ".nvidia-ci-config.json")
        assertTrue(
            "NVIDIA CI config is missing. The Android 16 workflow must stage it privately before instrumentation.",
            configFile.isFile && configFile.length() > 0
        )
        val config = try {
            JSONObject(configFile.readText(Charsets.UTF_8))
        } finally {
            // Remove the plaintext transfer immediately; the API key is encrypted below.
            configFile.delete()
        }

        val apiKey = config.optString("apiKey")
        val baseUrl = config.optString("baseUrl").trim().trimEnd('/')
        val nemotronModel = config.optString("nemotronModel").trim()
        val glmModel = config.optString("glmModel").trim()
        assertTrue("NVIDIA_API_KEY is missing or malformed.", apiKey.startsWith("nvapi-") && apiKey.length > 20)
        assertEquals("Unexpected NVIDIA OpenAI-compatible endpoint.", "https://integrate.api.nvidia.com/v1", baseUrl)
        assertTrue("NVIDIA_NEMOTRON_MODEL must be supplied by the workflow variable.", nemotronModel.isNotBlank())
        assertTrue("NVIDIA_GLM_MODEL must be supplied by the workflow variable.", glmModel.isNotBlank())
        assertTrue("NVIDIA test models must be distinct.", nemotronModel != glmModel)

        val workspace = WorkspaceFolderAccess(context)
        assertFalse("Live model testing must use Oreshnik's private workspace, not a user-linked external folder.", workspace.isExternalSelected)
        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue("The XAPK must include its Ubuntu ARM64 rootfs payload.", ubuntu.isBundledPayloadPresent())
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu did not become ready before live provider testing.", ubuntu.isInstalled())

        val providerStore = ProviderProfileStore(context)
        val vault = ApiKeyVault(context)
        val agentStore = AgentProfileStore(context)
        val preferences = AgentPreferences(context)
        val permissions = ToolPermissionStore(context)

        val previousProviderId = providerStore.activeId()
        val previousBaseUrl = preferences.baseUrl
        val previousModel = preferences.model
        val previousFallbacks = preferences.fallbackModels
        val previousReasoning = preferences.reasoningEffort
        val previousMaxSteps = preferences.maxAgentSteps
        val previousApprovalMode = permissions.approvalMode()
        val previousWorkspaceCommandGrant = permissions.isGranted("workspace_command")
        val previousDeveloperCategory = preferences.isToolCategoryEnabled("developer")
        val originalAgent: AgentProfile = agentStore.active()

        val runSuffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val models = listOf(
            ModelCase("Nemotron 550B", "ci-nvidia-nemotron-" + runSuffix, nemotronModel),
            ModelCase("GLM 5.3 Flash", "ci-nvidia-glm-" + runSuffix, glmModel)
        )
        val failures = mutableListOf<String>()

        try {
            models.forEach { model ->
                val profile = ProviderProfile(
                    id = model.profileId,
                    name = "CI " + model.name,
                    baseUrl = baseUrl,
                    model = model.modelId,
                    fallbackModels = "",
                    reasoningEffort = "none"
                )
                providerStore.save(profile)
                vault.save(apiKey, profile.id)
            }

            preferences.baseUrl = baseUrl
            preferences.model = models.first().modelId
            preferences.fallbackModels = ""
            preferences.reasoningEffort = "none"
            preferences.maxAgentSteps = 12
            preferences.setToolCategoryEnabled("developer", true)

            permissions.grant("workspace_command")
            // Workspace command execution normally asks for confirmation. This is an isolated,
            // freshly-created CI Android 16 container running only harmless Python print/verify
            // commands in the app-private workspace.
            permissions.setApprovalMode(ToolPermissionStore.MODE_ALLOW_ALL)

            agentStore.save(
                originalAgent.copy(
                    model = models.first().modelId,
                    reasoningEffort = "none",
                    toolIds = setOf("workspace_command"),
                    systemPrompt = "You are Oreshnik's live CI Chat agent. Use only the enabled Oreshnik tools, obey their schemas exactly, and report only results returned by tools."
                )
            )

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForChatShell(scenario)

                models.forEach { model ->
                    val directToken = "NVIDIA_CI_" + runSuffix + "_" + model.profileId + "_DIRECT"
                    collectFailure(failures, model.name, "workspace_command_run") {
                        activateModelAndVerifyTools(scenario, model)
                        val directRun = runChatPrompt(
                            scenario,
                            directToken,
                            directPrompt(directToken),
                            "workspace_command_run"
                        )
                        verifyRun(
                            scenario = scenario,
                            run = directRun,
                            expectedOutput = "NVIDIA_DIRECT_TOOL_OK",
                            expectedSecondaryOutput = "Linux/aarch64",
                            label = model.name + " direct Ubuntu command"
                        )
                    }
                    runCatching { awaitAgentIdle(scenario) }

                    val pipelineToken = "NVIDIA_CI_" + runSuffix + "_" + model.profileId + "_PIPELINE"
                    collectFailure(failures, model.name, "workspace_command_pipeline") {
                        activateModelAndVerifyTools(scenario, model)
                        val pipelineRun = runChatPrompt(
                            scenario,
                            pipelineToken,
                            pipelinePrompt(pipelineToken),
                            "workspace_command_pipeline"
                        )
                        verifyRun(
                            scenario = scenario,
                            run = pipelineRun,
                            expectedOutput = "NVIDIA_PIPELINE_HANDOFF_OK",
                            expectedSecondaryOutput = "Pipeline recovered from an earlier failure",
                            label = model.name + " Ubuntu pipeline handoff/recovery"
                        )
                    }
                    runCatching { awaitAgentIdle(scenario) }
                }
            }
        } finally {
            // Clean up even when a model returns a malformed tool call, rejects the request,
            // times out, or fails an assertion.
            configFile.delete()
            models.forEach { model ->
                runCatching { vault.save("", model.profileId) }
                runCatching { providerStore.delete(model.profileId) }
            }
            runCatching { agentStore.save(originalAgent); agentStore.setActive(originalAgent.id) }
            runCatching { preferences.baseUrl = previousBaseUrl }
            runCatching { preferences.model = previousModel }
            runCatching { preferences.fallbackModels = previousFallbacks }
            runCatching { preferences.reasoningEffort = previousReasoning }
            runCatching { preferences.maxAgentSteps = previousMaxSteps }
            runCatching { preferences.setToolCategoryEnabled("developer", previousDeveloperCategory) }
            runCatching {
                if (previousWorkspaceCommandGrant) permissions.grant("workspace_command")
                else permissions.revoke("workspace_command")
                permissions.setApprovalMode(previousApprovalMode)
            }
            runCatching {
                if (previousProviderId.isNotBlank() && providerStore.list().any { it.id == previousProviderId }) {
                    providerStore.setActive(previousProviderId)
                }
            }
        }

        assertTrue(
            "One or more NVIDIA Chat/tool tests failed:\n" + failures.joinToString("\n"),
            failures.isEmpty()
        )
    }

    private fun waitForChatShell(scenario: ActivityScenario<MainActivity>) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.elapsedRealtime() + 60_000L
        var ready = false
        while (!ready && SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                ready = runCatching {
                    activity.chatScreenActive &&
                        activity.appDrawer.isLaidOut &&
                        activity.taskRunStore.list().let { true } &&
                        activity.extrasStore.allPersisted().let { true }
                }.getOrDefault(false)
            }
            if (!ready) SystemClock.sleep(250L)
        }
        assertTrue("MainActivity did not finish initializing its Chat agent shell.", ready)
    }

    private fun activateModelAndVerifyTools(
        scenario: ActivityScenario<MainActivity>,
        model: ModelCase
    ) {
        var failure: String? = null
        scenario.onActivity { activity ->
            runCatching {
                val provider = activity.providerProfileStore.list().first { it.id == model.profileId }
                activity.providerProfileStore.setActive(provider.id)
                activity.applyProviderProfile(provider)
                val agent = activity.agentProfileStore.active()
                activity.agentProfileStore.save(
                    agent.copy(
                        model = model.modelId,
                        reasoningEffort = "none",
                        toolIds = setOf("workspace_command"),
                        systemPrompt = "You are Oreshnik's live CI Chat agent. Use only the enabled Oreshnik tools, obey their schemas exactly, and report only results returned by tools."
                    )
                )
                activity.prefs.maxAgentSteps = 12
                activity.prefs.fallbackModels = ""
                activity.prefs.reasoningEffort = "none"
                activity.chat()

                val toolDefinitions = activity.buildAgentToolDefinitions()
                val exposedNames = (0 until toolDefinitions.first.length()).mapNotNull { index ->
                    toolDefinitions.first.optJSONObject(index)?.optJSONObject("function")?.optString("name")
                }.toSet()
                assertTrue("workspace_command_run is not exposed to Chat for " + model.name, "workspace_command_run" in exposedNames)
                assertTrue("workspace_command_pipeline is not exposed to Chat for " + model.name, "workspace_command_pipeline" in exposedNames)
                assertEquals("workspace_command", toolDefinitions.third["workspace_command_run"])
                assertEquals("workspace_command", toolDefinitions.third["workspace_command_pipeline"])
                assertTrue("python3 is not present in the real Ubuntu command inventory.", "python3" in activity.workspaceCommandTool.availableCommands())
            }.onFailure { failure = it.message ?: it.javaClass.simpleName }
        }
        assertTrue("Could not activate " + model.name + " in Oreshnik: " + failure.orEmpty(), failure == null)
    }

    private fun runChatPrompt(
        scenario: ActivityScenario<MainActivity>,
        token: String,
        prompt: String,
        expectedTool: String
    ): TaskRun {
        assertFalse(
            "The isolated provider prompt must not trigger the separate mandatory specialist-swarm policy.",
            WorkspaceTaskPolicy.requiresSwarm(prompt)
        )
        var failure: String? = null
        var previousSessionId: String? = null
        scenario.onActivity { activity ->
            runCatching {
                assertFalse("A previous Chat task is still running.", activity.activeTaskJob?.isActive == true)
                previousSessionId = activity.sessionStore.activeId()
                // Keep every live provider/tool probe in a clean Chat session. Otherwise the
                // next model inherits the previous model's direct/pipeline tool transcripts.
                activity.startNewSession(null)
            }.onFailure { failure = it.message ?: it.javaClass.simpleName }
        }
        assertTrue("Could not request a clean Chat session: " + failure.orEmpty(), failure == null)
        val sessionDeadline = SystemClock.elapsedRealtime() + 20_000L
        var isolatedSessionReady = false
        while (!isolatedSessionReady && SystemClock.elapsedRealtime() < sessionDeadline) {
            scenario.onActivity { activity ->
                val currentSessionId = activity.sessionStore.activeId()
                isolatedSessionReady = !currentSessionId.isNullOrBlank() &&
                    currentSessionId != previousSessionId && activity.messages.isEmpty() &&
                    activity.activeTaskJob?.isActive != true
            }
            if (!isolatedSessionReady) SystemClock.sleep(100L)
        }
        assertTrue("Oreshnik did not finish creating a fresh isolated Chat session for " + expectedTool, isolatedSessionReady)
        scenario.onActivity { activity ->
            runCatching { activity.send(prompt) }
                .onFailure { failure = it.message ?: it.javaClass.simpleName }
        }
        assertTrue("Could not submit the " + expectedTool + " test to Oreshnik Chat: " + failure.orEmpty(), failure == null)
        return awaitTaskRun(scenario, token, expectedTool)
    }

    private fun awaitTaskRun(
        scenario: ActivityScenario<MainActivity>,
        token: String,
        expectedTool: String
    ): TaskRun {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.elapsedRealtime() + TASK_TIMEOUT_MS
        var latest: TaskRun? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                latest = activity.taskRunStore.list().firstOrNull { it.prompt.contains(token) }
            }
            val current = latest
            if (current != null && current.status in setOf("completed", "failed", "cancelled")) return current
            SystemClock.sleep(400L)
        }
        scenario.onActivity { activity -> activity.activeTaskJob?.cancel() }
        throw AssertionError(
            "Timed out waiting for " + expectedTool + " in Oreshnik Chat. Task status=" +
                (latest?.status ?: "not-started") + "; no credential values were recorded."
        )
    }

    private fun awaitAgentIdle(scenario: ActivityScenario<MainActivity>) {
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        var idle = false
        while (!idle && SystemClock.elapsedRealtime() < deadline) {
            scenario.onActivity { activity -> idle = activity.activeTaskJob?.isActive != true }
            if (!idle) SystemClock.sleep(200L)
        }
        assertTrue("Oreshnik did not return to an idle Chat state after the provider task.", idle)
    }

    private fun verifyRun(
        scenario: ActivityScenario<MainActivity>,
        run: TaskRun,
        expectedOutput: String,
        expectedSecondaryOutput: String,
        label: String
    ) {
        assertEquals(label + " did not complete successfully: " + run.detail.take(300), "completed", run.status)
        assertTrue("Task has no owning Chat session or placeholder.", run.conversationId.isNotBlank() && run.placeholderTimestamp > 0L)

        var stepEvidence = ""
        var chatReply = ""
        scenario.onActivity { activity ->
            stepEvidence = activity.extrasStore
                .get(run.conversationId, "assistant", run.placeholderTimestamp)
                .steps.joinToString("\n")
            chatReply = activity.messages
                .firstOrNull { it.role == "assistant" && it.createdAt == run.placeholderTimestamp }
                ?.content.orEmpty()
        }
        val toolRequestEvents = run.events.filter { it.label.startsWith("Tool requested:") }
        assertTrue(
            label + " never recorded a model-issued tool request " +
                "(status=${run.status}; detail=${run.detail.take(600)}; " +
                "events=${run.events.joinToString { it.label.take(160) }.take(1200)}; " +
                "assistantReply=${chatReply.take(1000)}).",
            toolRequestEvents.isNotEmpty()
        )
        // The execution timeline is the authoritative record of the actual tool result. Some
        // successful pipeline adapters persist their result as a completed tool step rather than
        // a TaskRun "success" event; validate the real output and recovery marker below instead.
        assertTrue(label + " did not preserve the actual tool output in Chat's execution timeline.", stepEvidence.contains(expectedOutput))
        assertTrue(label + " did not preserve the expected verification output: " + expectedSecondaryOutput, stepEvidence.contains(expectedSecondaryOutput))
        assertTrue(label + " did not deliver a final assistant reply back into Chat.", chatReply.isNotBlank())
    }

    private fun collectFailure(
        failures: MutableList<String>,
        model: String,
        test: String,
        action: () -> Unit
    ) {
        try {
            action()
        } catch (error: Throwable) {
            failures += model + " / " + test + ": " + (error.message ?: error.javaClass.simpleName)
        }
    }

    private fun directPrompt(token: String): String = """
        ORESHNIK LIVE PROVIDER CHECK: $token

        You are inside the real Oreshnik Chat agent, with its Ubuntu ARM64 workspace tools enabled.
        You MUST make one or more function calls to workspace_command_run as needed. Do not answer from memory,
        do not use workspace_preview_control, and do not call any other tool.

        Use these exact arguments (command and args are separate fields):
        {
          "command": "python3",
          "args": ["-c", "import platform; print('NVIDIA_DIRECT_TOOL_OK'); print(platform.system() + '/' + platform.machine())"],
          "timeout_seconds": 30
        }

        Wait for the real tool result. Then give a concise Chat reply that includes the exact output
        marker, the detected operating system/architecture, and the command exit status. Do not invent
        a result if the tool fails.
    """.trimIndent()

    private fun pipelinePrompt(token: String): String = """
        ORESHNIK LIVE PROVIDER CHECK: $token

        You are inside the real Oreshnik Chat agent, with its Ubuntu ARM64 workspace tools enabled.
        You MUST make one or more function calls to workspace_command_pipeline as needed. Do not answer from
        memory, do not use workspace_command_run or workspace_preview_control, and do not call any
        other tool.

        Use this exact two-step pipeline. Preserve command and args as separate fields and keep every
        step's args as a JSON array:
        {
          "timeout_seconds": 45,
          "steps": [
            {
              "command": "python3",
              "args": ["-c", "import sys; print('NVIDIA_PIPELINE_STAGE_ONE'); sys.exit(7)"],
              "role": "run",
              "label": "controlled first-step failure",
              "continue_on_error": true
            },
            {
              "command": "python3",
              "args": ["-c", "import os,pathlib,sys; p=os.environ.get('ORESHNIK_PREVIOUS_OUTPUT_FILE',''); data=pathlib.Path(p).read_text() if p else ''; ok=p.startswith('/tmp/oreshnik-pipeline-') and 'NVIDIA_PIPELINE_STAGE_ONE' in data; print('NVIDIA_PIPELINE_HANDOFF_OK' if ok else 'NVIDIA_PIPELINE_HANDOFF_FAILED'); raise SystemExit(0 if ok else 11)"],
              "role": "verify",
              "label": "verify prior step output handoff",
              "recovers_previous_failures": true
            }
          ]
        }

        Wait for the real pipeline result. Then reply with the exact NVIDIA_PIPELINE_HANDOFF_OK marker and
        confirm that the pipeline recovered from the deliberately failed first step. Do not claim
        recovery unless the tool result confirms it.
    """.trimIndent()

    companion object {
        private const val TASK_TIMEOUT_MS = 8 * 60 * 1_000L
    }
}
