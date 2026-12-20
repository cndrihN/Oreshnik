package com.cndrih.oreshnik.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import org.json.JSONArray

@RunWith(AndroidJUnit4::class)
class HeadlessProgramsSmokeTest {
    private data class ProgramCase(
        val command: String,
        val args: List<String>,
        val timeoutSeconds: Long = 90,
        val expectedOutputFile: String? = null
    )

    @Test
    fun bundledHeadlessProgramsExecuteSafelyThroughWorkspaceCommandTool() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue("The XAPK must include the bundled Ubuntu ARM64 rootfs.", ubuntu.isBundledPayloadPresent())
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu ARM64 userspace did not become ready.", ubuntu.isInstalled())
        val sdk = AndroidSdkManager(context).installOrUpdate()
        assertTrue("Ubuntu Android SDK/NDK component did not verify: ${sdk.message}", sdk.installed)

        val access = WorkspaceFolderAccess(context)
        assertTrue("Headless program smoke tests must use Oreshnik's private workspace.", !access.isExternalSelected)
        val project = File(access.root, ".oreshnik-headless-smoke-" + System.nanoTime()).apply { mkdirs() }

        val programs = listOf(
            ProgramCase("ffprobe", listOf("-version")),
            ProgramCase("ffmpeg", listOf(
                "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "color=c=blue:s=64x64:d=0.25",
                "-frames:v", "2", "-c:v", "mpeg4", "smoke-media.mp4"
            ), expectedOutputFile = "smoke-media.mp4"),
            ProgramCase("ffprobe", listOf(
                "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=codec_name,width,height",
                "-of", "csv=s=x:p=0", "smoke-media.mp4"
            )),
            ProgramCase("npx", listOf("--version")),
            ProgramCase("pip3", listOf("--version")),
            ProgramCase("python3", listOf("--version")),
            ProgramCase("pip", listOf("--version")),
            ProgramCase("php", listOf("-v")),
            ProgramCase("composer", listOf("--version")),
            ProgramCase("node", listOf("--version")),
            ProgramCase("npm", listOf("--version")),
            ProgramCase("go", listOf("version")),
            ProgramCase("rustc", listOf("--version")),
            ProgramCase("cargo", listOf("--version")),
            ProgramCase("kotlin", listOf("-version")),
            ProgramCase("gradle", listOf("--version"), 120),
            ProgramCase("java", listOf("-version")),
            ProgramCase("javac", listOf("-version")),
            ProgramCase("git", listOf("--version")),
            ProgramCase("curl", listOf("--version")),
            ProgramCase("wget", listOf("--version")),
            ProgramCase("rsync", listOf("--version")),
            ProgramCase("sqlite3", listOf("--version")),
            ProgramCase("jq", listOf("--version")),
            ProgramCase("nuclei", listOf("-version")),
            ProgramCase("httpx", listOf("-version")),
            ProgramCase("subfinder", listOf("-version")),
            ProgramCase("gobuster", listOf("--help")),
            ProgramCase("ffuf", listOf("-V")),
            ProgramCase("sqlmap", listOf("--version")),
            ProgramCase("dirsearch", listOf("--version")),
            ProgramCase("wafw00f", listOf("--version")),
            ProgramCase("commix", listOf("--version")),
            ProgramCase("xsstrike", listOf("--help")),
            ProgramCase("jadx", listOf("--version")),
            ProgramCase("apktool", listOf("--version")),
            ProgramCase("smali", listOf("--version")),
            ProgramCase("baksmali", listOf("--version")),
            ProgramCase("dexdump", listOf("-h")),
            ProgramCase("dbus-run-session", listOf("--", "sh", "-c", "printf DBUS_RUN_SESSION_OK")),
            ProgramCase("ninja", listOf("--version")),
            ProgramCase("ndk-build", listOf("--version")),
            ProgramCase("adb", listOf("version")),
            ProgramCase("fastboot", listOf("--version")),
            ProgramCase("sdkmanager", listOf("--version")),
            ProgramCase("aapt2", listOf("version")),
            ProgramCase("clang", listOf("--version")),
            ProgramCase("clang++", listOf("--version")),
            ProgramCase("cmake", listOf("--version")),
            ProgramCase("nikto", listOf("-Version")),
            ProgramCase("radare2", listOf("-v")),
            ProgramCase("lftp", listOf("--version")),
            ProgramCase("smbclient", listOf("--version")),
            ProgramCase("ssh", listOf("-V")),
            ProgramCase("logrotate", listOf("--version")),
            ProgramCase("fc-match", listOf("sans"))
        )

        val categoryPreferences = context.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
        val smokeCategories = listOf(
            "memory_debug", "apk_reverse", "network", "security_audit", "storage", "developer",
            "security_audit_default_enabled_v1"
        )
        val previousCategoryValues = smokeCategories.associateWith { key ->
            if (categoryPreferences.contains(key)) categoryPreferences.getBoolean(key, true) else null
        }
        val failures = mutableListOf<String>()

        try {
            val categoryEditor = categoryPreferences.edit()
            smokeCategories.forEach { categoryEditor.putBoolean(it, true) }
            if (!categoryEditor.commit()) {
                failures += "Could not enable required command categories for isolated runtime smoke tests."
            }

            val tool = WorkspaceCommandTool(context, access)
            val inventory = runCatching { tool.availableCommands().toSet() }
                .onFailure { failures += "Could not enumerate Ubuntu workspace commands: ${it.message}" }
                .getOrDefault(emptySet())
            // GUI binaries are inventory-checked here; they are launched only in UbuntuDesktopEndToEndTest,
            // after the embedded X11/XFCE session is authenticated and ready.
            val requiredPrograms = programs.map { it.command } + listOf(
                "dbus-run-session", "xfce4-session", "xfce4-panel", "xfdesktop", "xfwm4",
                "xfce4-terminal", "thunar", "mousepad", "xfce4-settings-manager",
                "xfce4-appfinder", "xfce4-screenshooter", "xfce4-taskmanager",
                "xarchiver", "ristretto", "galculator", "xwininfo", "xdpyinfo",
                "xset", "xhost", "fc-match"
            )
            val missing = requiredPrograms.distinct().filterNot { it in inventory }.toMutableList()

            if (missing.isNotEmpty()) failures += "The Ubuntu command inventory is missing bundled programs: $missing"

            programs.forEach { program ->
                try {
                    val result = tool.execute(
                        ToolRequest(
                            arguments = mapOf(
                                "action" to "run",
                                "project" to project.name,
                                "command" to program.command,
                                "args" to JSONArray(program.args).toString(),
                                "timeout_seconds" to program.timeoutSeconds.toString()
                            )
                        )
                    )
                    if (!result.success || !result.output.contains("Exit code: 0")) {
                        failures += "${program.command} failed through workspace_command: ${result.output.take(1200)}"
                    }
                    val hasExpectedOutput = program.expectedOutputFile?.let { relative ->
                        val outputFile = File(project, relative).canonicalFile
                        outputFile.path.startsWith(project.canonicalPath + File.separator) &&
                            outputFile.isFile && outputFile.length() > 0L
                    } ?: result.output.substringAfter("Exit code: 0").isNotBlank()
                    if (!hasExpectedOutput) {
                        failures += "${program.command} produced neither its expected output file nor version/help text through workspace_command."
                    }
                } catch (error: Throwable) {
                    failures += "${program.command} threw ${error.javaClass.simpleName}: ${error.message}"
                }
            }
        } finally {
            val restoreCategories = categoryPreferences.edit()
            previousCategoryValues.forEach { (key, value) ->
                if (value == null) restoreCategories.remove(key) else restoreCategories.putBoolean(key, value)
            }
            if (!restoreCategories.commit()) {
                failures += "Could not restore tool-category settings after the runtime smoke test."
            }
            project.deleteRecursively()
        }
        assertTrue(
            "Headless Ubuntu smoke test collected ${failures.size} failure(s):\n" + failures.joinToString("\n"),
            failures.isEmpty()
        )
    }
}
