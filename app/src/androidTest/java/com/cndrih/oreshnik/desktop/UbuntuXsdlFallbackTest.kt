package com.cndrih.oreshnik.desktop

import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cndrih.oreshnik.tools.AndroidSdkManager
import com.cndrih.oreshnik.tools.ToolRequest
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceCommandTool
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Required integration test. The Android 16 regression device must have XServer XSDL
 * installed (package x.org.server); absence is a test failure, never a silent skip.
 */
@RunWith(AndroidJUnit4::class)
class UbuntuXsdlFallbackTest {
    @Test
    fun installedXsdlFallbackRunsUbuntuXfceAndGraphicalApplications() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val launchIntent = context.packageManager.getLaunchIntentForPackage(UbuntuDesktopService.XSDL_PACKAGE)
        assertNotNull(
            "XServer XSDL must be installed on the Android 16 regression device (package x.org.server).",
            launchIntent
        )

        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue("The complete XAPK must include the Ubuntu ARM64 rootfs payload.", ubuntu.isBundledPayloadPresent())
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu ARM64 userspace did not become ready.", ubuntu.isInstalled())

        val sdk = AndroidSdkManager(context).installOrUpdate()
        assertTrue("Ubuntu Android SDK/NDK component did not verify: ${sdk.message}", sdk.installed)

        val access = WorkspaceFolderAccess(context)
        assertFalse("XSDL fallback test must use Oreshnik's private workspace.", access.isExternalSelected)
        val commandTool = WorkspaceCommandTool(context, access)
        val desktopLog = File(ubuntu.persistentLogDirectory, "desktop-session.log")
        desktopLog.writeText("")

        try {
            // Open XSDL first and wait for its display socket before asking the service to
            // launch XFCE. This removes the old race where the service exhausted its 60s
            // socket wait while XSDL was still showing its first-run UI.
            launchIntent!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            assertTrue(
                "XServer XSDL did not open its local display on 127.0.0.1:${UbuntuDesktopService.XSDL_PORT}.",
                waitUntil(90_000L) { canConnect(UbuntuDesktopService.XSDL_PORT, 250) }
            )
            UbuntuDesktopService.startXsdl(context)

            val ready = waitUntil(150_000L) {
                desktopLog.isFile && runCatching {
                    desktopLog.readText().contains("XSDL_XFCE_READY")
                }.getOrDefault(false)
            }
            if (!ready) {
                throw AssertionError(
                    "Ubuntu XFCE did not start on XServer XSDL display 127.0.0.1:0. " +
                        "Keep XServer XSDL in the foreground and complete any first-run display prompt. " +
                        "desktop-session.log: " +
                        desktopLog.takeIf { it.isFile }?.readText()?.takeLast(8000).orEmpty()
                )
            }

            val shell = """
                set -eu
                export DISPLAY=127.0.0.1:0
                unset XAUTHORITY
                XHOST_OUTPUT="${'$'}(xhost 2>/dev/null)"
                printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
                printf '%s\n' "${'$'}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1'
                xdpyinfo -display "${'$'}DISPLAY" >/tmp/oreshnik-xsdl-xdpyinfo.txt
                grep -q 'dimensions:' /tmp/oreshnik-xsdl-xdpyinfo.txt
                xwininfo -display "${'$'}DISPLAY" -root -tree >/tmp/oreshnik-xsdl-windows.txt
                mkdir -p /tmp/oreshnik-xsdl-smoke
                xfce4-terminal --disable-server --title="Oreshnik XSDL Fallback" --command="sh -c 'echo XSDL_TERMINAL_READY > /tmp/oreshnik-xsdl-smoke/terminal-marker; sleep 12'" >/tmp/oreshnik-xsdl-smoke/terminal.log 2>&1 &
                mousepad /tmp/oreshnik-xsdl-smoke/editor.txt >/tmp/oreshnik-xsdl-smoke/mousepad.log 2>&1 &
                sleep 4
                xwininfo -display "${'$'}DISPLAY" -root -tree >/tmp/oreshnik-xsdl-smoke/windows.txt
                test -s /tmp/oreshnik-xsdl-smoke/terminal-marker
                grep -qi 'Oreshnik XSDL Fallback' /tmp/oreshnik-xsdl-smoke/windows.txt
                grep -qi 'Mousepad' /tmp/oreshnik-xsdl-smoke/windows.txt
                echo XSDL_XFCE_GUI_WINDOWS_OK
            """.trimIndent()

            val result = commandTool.execute(
                ToolRequest(
                    arguments = mapOf(
                        "action" to "run",
                        "project" to ".",
                        "command" to "sh",
                        "args" to org.json.JSONArray(listOf("-c", shell)).toString(),
                        "timeout_seconds" to "45"
                    )
                )
            )
            assertTrue(
                "XSDL Ubuntu GUI smoke test failed: ${result.output.take(6000)}",
                result.success && result.output.contains("XSDL_XFCE_GUI_WINDOWS_OK")
            )
        } finally {
            UbuntuDesktopService.stop(context)
            val serviceStopped = waitUntil(20_000L) { !UbuntuDesktopService.isSessionActive(context) }
            assertTrue("Ubuntu foreground service did not stop after XSDL regression cleanup.", serviceStopped)
            // XServer XSDL owns its own server Activity; the user may leave it open for another session.
        }
    }

    private fun canConnect(port: Int, timeoutMs: Int): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), timeoutMs) }
        true
    }.getOrDefault(false)

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            SystemClock.sleep(250L)
        }
        return runCatching { condition() }.getOrDefault(false)
    }
}
