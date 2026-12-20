package com.cndrih.oreshnik.desktop

import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cndrih.oreshnik.tools.AndroidSdkManager
import com.cndrih.oreshnik.tools.ToolRequest
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceCommandTool
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Optional integration test. It skips on CI devices without XServer XSDL installed.
 * Install XServer XSDL (package x.org.server) to execute this test on a device.
 */
@RunWith(AndroidJUnit4::class)
class UbuntuXsdlFallbackTest {
    @Test
    fun installedXsdlFallbackRunsUbuntuXfceAndGraphicalApplications() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val launchIntent = context.packageManager.getLaunchIntentForPackage(UbuntuDesktopService.XSDL_PACKAGE)
        assumeTrue(
            "XServer XSDL is not installed; install package x.org.server to run this optional fallback test.",
            launchIntent != null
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
            UbuntuDesktopService.startXsdl(context)
            launchIntent!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)

            val ready = waitUntil(100_000L) {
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

            val result = commandTool.execute(
                ToolRequest(
                    arguments = mapOf(
                        "action" to "run",
                        "project" to ".",
                        "command" to "sh",
                        "args" to org.json.JSONArray(
                            listOf(
                                "-c",
                                """
                                set -eu
                                export DISPLAY=127.0.0.1:0
                                unset XAUTHORITY
                                XHOST_OUTPUT="${'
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
                                """
                            )
                        ).toString(),
                        "timeout_seconds" to "45"
                    )
                )
            )
            assertTrue("XSDL Ubuntu GUI smoke test failed: ${result.output.take(6000)}",
                result.success && result.output.contains("XSDL_XFCE_GUI_WINDOWS_OK"))
        } finally {
            UbuntuDesktopService.stop(context)
            // XServer XSDL owns its own server Activity; the user may leave it open for another session.
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            SystemClock.sleep(250L)
        }
        return runCatching { condition() }.getOrDefault(false)
    }
}
}(xhost 2>/dev/null)"
                                printf '%s\\n' "${'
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
                                """
                            )
                        ).toString(),
                        "timeout_seconds" to "45"
                    )
                )
            )
            assertTrue("XSDL Ubuntu GUI smoke test failed: ${result.output.take(6000)}",
                result.success && result.output.contains("XSDL_XFCE_GUI_WINDOWS_OK"))
        } finally {
            UbuntuDesktopService.stop(context)
            // XServer XSDL owns its own server Activity; the user may leave it open for another session.
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            SystemClock.sleep(250L)
        }
        return runCatching { condition() }.getOrDefault(false)
    }
}
}{XHOST_OUTPUT}" | grep -qi 'access control enabled'
                                printf '%s\\n' "${'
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
                                """
                            )
                        ).toString(),
                        "timeout_seconds" to "45"
                    )
                )
            )
            assertTrue("XSDL Ubuntu GUI smoke test failed: ${result.output.take(6000)}",
                result.success && result.output.contains("XSDL_XFCE_GUI_WINDOWS_OK"))
        } finally {
            UbuntuDesktopService.stop(context)
            // XServer XSDL owns its own server Activity; the user may leave it open for another session.
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            SystemClock.sleep(250L)
        }
        return runCatching { condition() }.getOrDefault(false)
    }
}
}{XHOST_OUTPUT}" | grep -Fq '127.0.0.1'
                                xdpyinfo -display "${'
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
                                """
                            )
                        ).toString(),
                        "timeout_seconds" to "45"
                    )
                )
            )
            assertTrue("XSDL Ubuntu GUI smoke test failed: ${result.output.take(6000)}",
                result.success && result.output.contains("XSDL_XFCE_GUI_WINDOWS_OK"))
        } finally {
            UbuntuDesktopService.stop(context)
            // XServer XSDL owns its own server Activity; the user may leave it open for another session.
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            SystemClock.sleep(250L)
        }
        return runCatching { condition() }.getOrDefault(false)
    }
}
}DISPLAY" >/tmp/oreshnik-xsdl-xdpyinfo.txt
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
                                """
                            )
                        ).toString(),
                        "timeout_seconds" to "45"
                    )
                )
            )
            assertTrue("XSDL Ubuntu GUI smoke test failed: ${result.output.take(6000)}",
                result.success && result.output.contains("XSDL_XFCE_GUI_WINDOWS_OK"))
        } finally {
            UbuntuDesktopService.stop(context)
            // XServer XSDL owns its own server Activity; the user may leave it open for another session.
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            SystemClock.sleep(250L)
        }
        return runCatching { condition() }.getOrDefault(false)
    }
}
