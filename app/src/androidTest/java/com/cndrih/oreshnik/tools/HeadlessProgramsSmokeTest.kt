package com.cndrih.oreshnik.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
        val timeoutSeconds: Long = 90
    )

    @Test
    fun bundledHeadlessProgramsExecuteSafelyThroughWorkspaceCommandTool() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue("The XAPK must include the bundled Ubuntu ARM64 rootfs.", ubuntu.isBundledPayloadPresent())
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu ARM64 userspace did not become ready.", ubuntu.isInstalled())

        val access = WorkspaceFolderAccess(context)
        assertTrue("Headless program smoke tests must use Oreshnik's private workspace.", !access.isExternalSelected)
        val project = File(access.root, ".oreshnik-headless-smoke-" + System.nanoTime()).apply { mkdirs() }

        val programs = listOf(
            ProgramCase("ffprobe", listOf("-version")),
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
            ProgramCase("gobuster", listOf("version")),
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
            ProgramCase("Xtigervnc", listOf("-help")),
            ProgramCase("sh", listOf("-c", "printf 'Oreshnik-CI-Smoke-Password\\n' | vncpasswd -f >/dev/null && printf VNC_PASSWORD_FILTER_OK")),
            ProgramCase("websockify", listOf("--version")),
            ProgramCase("tigervncserver", listOf("-list")),
            ProgramCase("sh", listOf("-c", "novnc_proxy --help >/dev/null 2>&1; status=$?; test \"$status\" -eq 2 && printf NOVNC_HELP_OK")),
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
            ProgramCase("ffmpeg", listOf("-version")),
            ProgramCase("nikto", listOf("-Version")),
            ProgramCase("radare2", listOf("-v")),
            ProgramCase("lftp", listOf("--version")),
            ProgramCase("smbclient", listOf("--version")),
            ProgramCase("ssh", listOf("-V")),
            ProgramCase("logrotate", listOf("--version")),
            ProgramCase("startxfce4", listOf("--help")),
            ProgramCase("xfce4-session", listOf("--version")),
            ProgramCase("xfce4-panel", listOf("--version")),
            ProgramCase("xfdesktop", listOf("--version")),
            ProgramCase("xfwm4", listOf("--version")),
            ProgramCase("xfce4-terminal", listOf("--version"))
        )

        try {
            val tool = WorkspaceCommandTool(context, access)
            val inventory = tool.availableCommands().toSet()
            val requiredPrograms = programs.map { it.command } + listOf(
                "vncpasswd", "novnc_proxy", "Xtigervnc", "tigervncserver"
            )
            val missing = requiredPrograms.distinct().filterNot { it in inventory }
            assertTrue("The Ubuntu command inventory is missing bundled programs: $missing", missing.isEmpty())

            programs.forEach { program ->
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
                assertTrue(
                    "${program.command} failed through workspace_command: ${result.output.take(1200)}",
                    result.success && result.output.contains("Exit code: 0")
                )
                assertTrue("${program.command} returned no version/help output through workspace_command.",
                    result.output.substringAfter("Exit code: 0").isNotBlank())
            }
        } finally {
            project.deleteRecursively()
        }
    }
}
