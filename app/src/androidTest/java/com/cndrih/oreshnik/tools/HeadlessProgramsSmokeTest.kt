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
            ProgramCase("Xtigervnc", listOf("-help")),
            ProgramCase("sh", listOf("-c", "if command -v vncpasswd >/dev/null 2>&1; then printf 'Oreshnik-CI-Smoke-Password\\n' | vncpasswd -f >/dev/null; else printf 'Oreshnik-CI-Smoke-Password\\n' | tigervncpasswd -f >/dev/null; fi; printf VNC_PASSWORD_FILTER_OK")),
            ProgramCase("websockify", listOf("--help")),
            ProgramCase("sh", listOf("-c", "mkdir -p /tmp/oreshnik-tigervnc-wrapper-home && HOME=/tmp/oreshnik-tigervnc-wrapper-home tigervncserver -list")),
            ProgramCase("python3", listOf("-c", """
import subprocess, time, socket, urllib.request, base64, os
vnc_log = open('/tmp/oreshnik-xvnc-smoke.log', 'w')
proxy_log = open('/tmp/oreshnik-novnc-smoke.log', 'w')
# Run Xtigervnc directly; -fg belongs to the tigervncserver wrapper, not this binary.
vnc = subprocess.Popen(
    ['Xtigervnc', ':99', '-geometry', '640x480', '-rfbport', '59199',
     '-localhost', 'yes', '-SecurityTypes', 'None'],
    stdout=vnc_log, stderr=vnc_log
)
proxy = None
try:
    banner = b''
    for attempt in range(30):
        if vnc.poll() is not None:
            raise RuntimeError('Xtigervnc exited early; inspect /tmp/oreshnik-xvnc-smoke.log')
        try:
            with socket.create_connection(('127.0.0.1', 59199), timeout=2) as connection:
                banner = connection.recv(12)
            break
        except OSError:
            time.sleep(1)
    if not banner.startswith(b'RFB '):
        raise RuntimeError('Xtigervnc did not return an RFB banner: ' + repr(banner))
    print('XVNC_SERVER_START_OK ' + banner.decode('ascii', errors='replace').strip())

    proxy = subprocess.Popen(
        ['novnc_proxy', '--listen', '127.0.0.1:16080', '--vnc', '127.0.0.1:59199'],
        stdout=proxy_log, stderr=proxy_log
    )
    page = b''
    for attempt in range(30):
        if proxy.poll() is not None:
            raise RuntimeError('novnc_proxy exited early; inspect /tmp/oreshnik-novnc-smoke.log')
        try:
            with urllib.request.urlopen('http://127.0.0.1:16080/', timeout=2) as response:
                page = response.read(65536)
            if page:
                break
        except Exception:
            time.sleep(1)
    if b'noVNC' not in page and b'vnc.html' not in page:
        raise RuntimeError('noVNC HTTP page was not served: ' + repr(page[:300]))

    key = base64.b64encode(os.urandom(16)).decode('ascii')
    request = (
        'GET /websockify HTTP/1.1\r\n'
        'Host: 127.0.0.1:16080\r\n'
        'Upgrade: websocket\r\n'
        'Connection: Upgrade\r\n'
        'Sec-WebSocket-Key: ' + key + '\r\n'
        'Sec-WebSocket-Version: 13\r\n'
        'Origin: http://127.0.0.1:16080\r\n\r\n'
    ).encode('ascii')
    with socket.create_connection(('127.0.0.1', 16080), timeout=5) as websocket:
        websocket.sendall(request)
        handshake = websocket.recv(2048)
    if b'101 Switching Protocols' not in handshake:
        raise RuntimeError('websockify did not upgrade the local WebSocket: ' + repr(handshake[:500]))
    print('NOVNC_HTTP_AND_WEBSOCKET_BRIDGE_OK')

finally:
    for process in (proxy, vnc):
        if process is not None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
    proxy_log.close()
    vnc_log.close()
"""), 60),
            ProgramCase("sh", listOf("-c", "novnc_proxy --help >/tmp/oreshnik-novnc-help.txt 2>&1; status=\$?; if [ \"\$status\" -eq 0 ] || [ \"\$status\" -eq 2 ]; then grep -qi usage /tmp/oreshnik-novnc-help.txt && printf NOVNC_HELP_OK; else cat /tmp/oreshnik-novnc-help.txt; exit \"\$status\"; fi")),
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
            ProgramCase("xfce4-session", listOf("--version")),
            ProgramCase("xfce4-panel", listOf("--version")),
            ProgramCase("xfdesktop", listOf("--version")),
            ProgramCase("xfwm4", listOf("--version")),
            ProgramCase("xfce4-terminal", listOf("--version")),
            ProgramCase("thunar", listOf("--version")),
            ProgramCase("mousepad", listOf("--version")),
            ProgramCase("xfce4-settings-manager", listOf("--version")),
            ProgramCase("xfce4-appfinder", listOf("--version")),
            ProgramCase("xfce4-screenshooter", listOf("--version")),
            ProgramCase("xfce4-taskmanager", listOf("--version")),
            ProgramCase("xarchiver", listOf("--version")),
            ProgramCase("ristretto", listOf("--version")),
            ProgramCase("galculator", listOf("--version")),
            ProgramCase("xwininfo", listOf("-version")),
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
            val requiredPrograms = programs.map { it.command } + listOf(
                "novnc_proxy", "Xtigervnc", "tigervncserver",
                "thunar", "mousepad", "xfce4-settings-manager", "xfce4-appfinder",
                "xfce4-screenshooter", "xfce4-taskmanager", "xarchiver", "ristretto",
                "galculator", "xwininfo", "xdpyinfo", "xset", "fc-match"
            )
            val missing = requiredPrograms.distinct().filterNot { it in inventory }.toMutableList()
            if (setOf("vncpasswd", "tigervncpasswd").none { it in inventory }) {
                missing += "vncpasswd or tigervncpasswd"
            }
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
