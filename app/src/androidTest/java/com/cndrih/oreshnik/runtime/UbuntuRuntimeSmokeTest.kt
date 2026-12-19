package com.cndrih.oreshnik.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cndrih.oreshnik.tools.AndroidSdkManager
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceCommandInput
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

@RunWith(AndroidJUnit4::class)
class UbuntuRuntimeSmokeTest {
    @Test
    fun bundledUbuntuRunsPythonAndCanManagePackages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ubuntu = UbuntuRuntimeManager(context)

        assertTrue(
            "Install the XAPK containing the Ubuntu OBB before running this test.",
            ubuntu.isBundledPayloadPresent()
        )
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu userspace did not become ready.", ubuntu.isInstalled())

        val project = File(context.filesDir, "ubuntu-runtime-smoke").apply { mkdirs() }
        val failures = mutableListOf<String>()
        fun expect(message: String, condition: Boolean) {
            if (!condition) failures += message
        }
        fun runChecked(
            command: String,
            args: List<String>,
            timeoutSeconds: Long = 120,
            stdin: String? = null
        ): String = try {
            run(ubuntu, context, project, command, args, timeoutSeconds, stdin)
        } catch (error: Throwable) {
            failures += "$command: ${error.message ?: error.javaClass.simpleName}"
            ""
        }

        val sdk = runCatching { runBlocking { AndroidSdkManager(context).installOrUpdate() } }
            .onFailure { failures += "Android SDK installation: ${it.message ?: it.javaClass.simpleName}" }
            .getOrElse { AndroidSdkManager(context).status() }
        expect("Ubuntu Android developer-toolchain component did not verify: ${sdk.message}", sdk.installed)
        expect("Android toolchain must be installed beneath the existing Ubuntu rootfs.",
            sdk.root.canonicalFile == File(ubuntu.rootfs, "opt/android-sdk").canonicalFile)
        expect("Expected stable Android Platform Tools 37.0.1: ${sdk.message}",
            sdk.message.contains("Platform Tools package 37.0.1"))
        val pythonVersion = runChecked("python3", listOf("--version"))
        expect("Ubuntu Python is unavailable: $pythonVersion", pythonVersion.contains("Python 3"))

        val stdinPython = runChecked("python3", listOf("-"),
            stdin = "print('ubuntu-stdin-ok')\n"
        )
        expect("Python could not execute source passed through stdin: $stdinPython",
            stdinPython.contains("ubuntu-stdin-ok"))
        val javaVersion = runChecked("java", listOf("-version"))
        expect("Ubuntu Java runtime is unavailable: $javaVersion", javaVersion.contains("openjdk") || javaVersion.contains("OpenJDK"))
        val javacVersion = runChecked("javac", listOf("-version"))
        expect("Ubuntu JDK compiler is unavailable: $javacVersion", javacVersion.contains("javac 21"))
        val gradleVersion = runChecked("gradle", listOf("--version"), timeoutSeconds = 120)
        expect("Ubuntu Gradle 9.9.4 is unavailable: $gradleVersion", gradleVersion.contains("Gradle 9.9.4"))

        // These are all Linux ARM64 userspace runtimes, not Android/Bionic app bundles.
        val php = runChecked("php", listOf("--version"))
        expect("PHP 8.4 is unavailable inside Ubuntu: $php", php.contains("PHP 8.4"))
        val composer = runChecked("composer", listOf("--version"))
        expect("Composer is unavailable inside Ubuntu: $composer", composer.contains("Composer version 2.11.3"))
        val node = runChecked("node", listOf("--version"))
        expect("Node.js runtime is unavailable inside Ubuntu: $node", node.contains("v26.13.1"))
        val npm = runChecked("npm", listOf("--version"))
        expect("npm runtime is unavailable inside Ubuntu: $npm", npm.contains("11.20.0"))
        val go = runChecked("go", listOf("version"))
        expect("Go toolchain is unavailable inside Ubuntu: $go", go.contains("linux/arm64"))
        val rust = runChecked("rustc", listOf("--version"))
        expect("Rust compiler is unavailable inside Ubuntu: $rust", rust.contains("rustc"))
        val cargo = runChecked("cargo", listOf("--version"))
        expect("Cargo is unavailable inside Ubuntu: $cargo", cargo.contains("cargo"))
        val kotlin = runChecked("kotlinc", listOf("-version"), timeoutSeconds = 60)
        expect("Kotlin CLI is unavailable inside Ubuntu: $kotlin", kotlin.contains("2.4.21"))
        val ssh = runChecked("ssh", listOf("-V"))
        expect("OpenSSH client is unavailable inside Ubuntu: $ssh", ssh.contains("OpenSSH"))
        val lftp = runChecked("lftp", listOf("--version"))
        expect("FTP/lftp client is unavailable inside Ubuntu: $lftp", lftp.contains("lftp"))
        val smb = runChecked("smbclient", listOf("--version"))
        expect("SMB client is unavailable inside Ubuntu: $smb", smb.contains("Version"))
        val ffmpeg = runChecked("ffmpeg", listOf("-version"))
        expect("FFmpeg is unavailable inside Ubuntu: $ffmpeg", ffmpeg.contains("ffmpeg version"))
        val logrotate = runChecked("logrotate", listOf("--version"))
        expect("Linux logrotate is unavailable inside Ubuntu: $logrotate", logrotate.contains("logrotate"))

        val logMarker = "ubuntu-runtime-log-smoke-${System.currentTimeMillis()}"
        runChecked("oreshnik-log", listOf(logMarker))
        val guestLog = File(ubuntu.persistentLogDirectory, "runtime.log")
        expect("Ubuntu system log was not persisted to the app-private log mount.",
            guestLog.isFile && guestLog.readText().contains(logMarker))

        // Confirm that logrotate is actually invoked by the logger, not just installed.
        guestLog.writeBytes(ByteArray(10 * 1024 * 1024 + 1) { 'x'.code.toByte() })
        val rotationMarker = "ubuntu-runtime-log-rotation-${System.currentTimeMillis()}"
        runChecked("oreshnik-log", listOf(rotationMarker))
        val rotatedLog = File(ubuntu.persistentLogDirectory, "runtime.log.1")
        expect("Ubuntu runtime log did not rotate after exceeding 10 MiB.",
            rotatedLog.isFile && rotatedLog.readText().contains(rotationMarker))
        expect("The active Ubuntu runtime log was not truncated after rotation.",
            guestLog.isFile && guestLog.length() < 1024L)

        // Add the Linux/AArch64 Android developer-toolchain component to the one persistent Ubuntu rootfs.
        // The ZIP is transiently staged inside that rootfs, never installed as a second runtime.
        val adb = runChecked("adb", listOf("version"))
        expect("Ubuntu Android ADB must be Platform Tools 37.0.1: $adb", adb.contains("37.0.0"))
        val fastboot = runChecked("fastboot", listOf("--version"))
        expect("Ubuntu Android fastboot is unavailable: $fastboot", fastboot.contains("37.0.0"))
        val sdkmanager = runChecked("sdkmanager", listOf("--version"), timeoutSeconds = 90)
        expect("Ubuntu Android SDK command-line tools are unavailable: $sdkmanager", sdkmanager.contains("22.0"))
        val sdkmanagerLink = File(ubuntu.rootfs, "usr/local/bin/sdkmanager").toPath()
        val sdkmanagerTarget = runCatching { java.nio.file.Files.readSymbolicLink(sdkmanagerLink) }
            .onFailure { failures += "sdkmanager PATH link could not be read: ${it.message}" }
            .getOrNull()
        if (sdkmanagerTarget != null) {
            runCatching { java.nio.file.Files.delete(sdkmanagerLink) }
                .onFailure { failures += "sdkmanager PATH link could not be removed: ${it.message}" }
            try {
                expect("sdkmanager was not discoverable directly from /opt/android-sdk after removing its convenience PATH link.",
                    ubuntu.availableCommandNames(5000).contains("sdkmanager"))
                val sdkmanagerFromSdkRoot = runChecked(
                    "sdkmanager", listOf("--version"), timeoutSeconds = 90
                )
                expect("Ubuntu sdkmanager did not execute directly from /opt/android-sdk: $sdkmanagerFromSdkRoot",
                    sdkmanagerFromSdkRoot.contains("22.0"))
            } finally {
                runCatching { java.nio.file.Files.createSymbolicLink(sdkmanagerLink, sdkmanagerTarget) }
                    .onFailure { failures += "sdkmanager PATH link could not be restored: ${it.message}" }
            }
        }
        val aapt2 = runChecked("aapt2", listOf("version"))
        expect("Ubuntu Android Build Tools aapt2 is unavailable: $aapt2", aapt2.contains("Android Asset Packaging Tool"))
        val clang = runChecked("clang", listOf("--version"))
        expect("Ubuntu Android NDK Clang is unavailable: $clang", clang.contains("clang version"))
        val clangxx = runChecked("clang++", listOf("--version"))
        expect("Ubuntu Android NDK Clang++ is unavailable: $clangxx", clangxx.contains("clang version"))
        val cmake = runChecked("cmake", listOf("--version"))
        expect("Ubuntu Android SDK CMake is unavailable: $cmake", cmake.contains("cmake version 4.1.2"))
        val toolchainInventory = ubuntu.availableCommandNames(5000).toSet()
        val requiredUbuntuCommands = setOf("adb", "fastboot", "sdkmanager", "aapt2", "clang", "clang++", "cmake", "ninja", "ndk-build")
        expect("Android toolchain commands are missing from Ubuntu's normal command inventory: ${requiredUbuntuCommands - toolchainInventory}",
            toolchainInventory.containsAll(requiredUbuntuCommands))
        val toolchainPathReport = runChecked("sh",
            listOf("-c", "printenv ANDROID_HOME; PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; export PATH; command -v clang; command -v clang++; command -v cmake; command -v ninja; command -v aapt2; command -v adb; command -v fastboot")
        ).lineSequence().filter { it.isNotBlank() }.toList()
        expect("Android SDK environment was not set inside Ubuntu: $toolchainPathReport",
            toolchainPathReport.firstOrNull() == "/opt/android-sdk")
        expect("Android compiler/build tools are not resolved from the same Ubuntu SDK root: $toolchainPathReport",
            toolchainPathReport.drop(1).size == 7 && toolchainPathReport.drop(1).all { it.startsWith("/usr/local/bin/") })
        listOf("clang", "clang++", "cmake", "ninja", "aapt2", "adb", "fastboot").forEach { command ->
            val guestLink = File(ubuntu.rootfs, "usr/local/bin/$command").toPath()
            expect("Ubuntu /usr/local/bin/$command should be a symbolic link.", java.nio.file.Files.isSymbolicLink(guestLink))
            runCatching {
                expect("Ubuntu /usr/local/bin/$command must use a relative target.",
                    !java.nio.file.Files.readSymbolicLink(guestLink).isAbsolute)
                expect("Ubuntu /usr/local/bin/$command must resolve inside /opt/android-sdk.",
                    guestLink.toFile().canonicalPath.startsWith(sdk.root.canonicalPath + File.separator))
            }.onFailure { failures += "Could not validate Ubuntu SDK link for $command: ${it.message}" }
        }
        val transientToolchainCache = File(ubuntu.rootfs, "var/cache/oreshnik")
        expect("Temporary Android toolchain ZIP was not removed from Ubuntu after installation.",
            transientToolchainCache.listFiles().orEmpty().none { it.name.startsWith("android-sdk-linux-") })

        File(project, "OreshnikJdkSmoke.java").writeText(
            "public class OreshnikJdkSmoke { public static void main(String[] args) { System.out.print(\"ubuntu-jdk-ok\"); } }"
        )
        runChecked("javac", listOf("OreshnikJdkSmoke.java"))
        val javaCompileResult = runChecked("java", listOf("OreshnikJdkSmoke"))
        expect("Ubuntu Java source compilation/execution failed: $javaCompileResult",
            javaCompileResult.contains("ubuntu-jdk-ok"))

        val deviceNodes = runChecked("sh",
            listOf("-c", "set -eu; test -d /dev/pts; test -c /dev/pts/ptmx; test -d /dev/shm; test -r /dev/random; echo UBUNTU_PSEUDO_DEVICES_OK")
        )
        expect("Ubuntu /dev/pts, /dev/shm or /dev/random is unavailable: $deviceNodes",
            deviceNodes.contains("UBUNTU_PSEUDO_DEVICES_OK"))

        val multiprocessingScript = File(project, "multiprocessing-smoke.py")
        multiprocessingScript.writeText("""
            import multiprocessing

            def child(queue):
                queue.put("python-multiprocessing-spawn-ok")

            if __name__ == "__main__":
                context = multiprocessing.get_context("spawn")
                queue = context.Queue()
                process = context.Process(target=child, args=(queue,))
                process.start()
                value = queue.get(timeout=20)
                process.join(timeout=20)
                if process.is_alive():
                    process.terminate()
                    process.join(timeout=5)
                    raise SystemExit("spawned Python child did not exit")
                if process.exitcode != 0:
                    raise SystemExit("spawned Python child exited with " + str(process.exitcode))
                print(value)
        """.trimIndent())
        val multiprocessingResult = runChecked("python3", listOf("multiprocessing-smoke.py"), timeoutSeconds = 60
        )
        expect("Ubuntu Python multiprocessing/spawn failed: $multiprocessingResult",
            multiprocessingResult.contains("python-multiprocessing-spawn-ok"))

        val pythonProcess = runChecked("python3",
            listOf("-c", "import subprocess,sys; print(sys.version_info.major); print(subprocess.check_output(['/usr/bin/env','bash','-lc','printf child-ok'], text=True))")
        )
        expect("Python subprocess major-version output missing.", pythonProcess.contains("3"))
        expect("Python subprocess output missing.", pythonProcess.contains("child-ok"))

        runChecked("python3", listOf("-m", "venv", ".venv"))
        val venvPrefix = runChecked("python3", listOf("-c", "import sys; print(sys.prefix)"))
        expect("Python did not activate the project virtual environment: $venvPrefix",
            venvPrefix.contains("/workspace/.venv"))
        val venvVersion = runChecked("python3", listOf("-m", "pip", "--version"))
        expect("Project virtual environment is not functional: $venvVersion", venvVersion.contains("pip"))

        runChecked("apt-get", listOf("update"), timeoutSeconds = 300)
        runChecked("apt-get",
            listOf("install", "-y", "--no-install-recommends", "tree"), timeoutSeconds = 240)
        val treeVersion = runChecked("tree", listOf("--version"))
        expect("APT-installed command was not executable: $treeVersion", treeVersion.contains("tree"))
        val jadxVersion = runChecked("jadx", listOf("--version"), timeoutSeconds = 90)
        expect("Ubuntu JADX decompiler is missing: $jadxVersion", jadxVersion.contains("1.5.7") || jadxVersion.contains("jadx"))
        val apktoolVersion = runChecked("apktool", listOf("--version"), timeoutSeconds = 90)
        expect("Ubuntu Apktool is missing: $apktoolVersion", apktoolVersion.contains("3.0.3") || apktoolVersion.contains("2.7.0"))
        // Radare2 is the required Ubuntu reverse-engineering tool; Rizin remains optional
        // because Ubuntu does not publish it in every supported ARM64 release pocket.
        expect("Ubuntu Radare2 reverse-engineering tool is missing.", ubuntu.isCommandAvailable("radare2"))
        val radareVersion = runChecked("radare2", listOf("-v"), timeoutSeconds = 60)
        expect("Ubuntu Radare2 reverse-engineering tool is not executable: $radareVersion", radareVersion.isNotBlank())
        if (ubuntu.isCommandAvailable("rizin")) {
            val rizinVersion = runChecked("rizin", listOf("-v"), timeoutSeconds = 60)
            expect("Optional Ubuntu Rizin installation is not executable: $rizinVersion", rizinVersion.isNotBlank())
        }
        val niktoVersion = runChecked("nikto", listOf("-Version"), timeoutSeconds = 60)
        expect("Ubuntu Nikto scanner is missing: $niktoVersion", niktoVersion.contains("Nikto"))
        runChecked("apt-get", listOf("remove", "-y", "tree"), timeoutSeconds = 180)
        assertTrue(
            "Ubuntu runtime smoke test collected ${failures.size} failure(s):\n" + failures.joinToString("\n"),
            failures.isEmpty()
        )
    }

    private fun run(
        ubuntu: UbuntuRuntimeManager,
        context: Context,
        project: File,
        command: String,
        args: List<String>,
        timeoutSeconds: Long = 120,
        stdin: String? = null
    ): String {
        val output = File(context.cacheDir, "ubuntu-smoke-${System.nanoTime()}.log")
        val process = ProcessBuilder(
            listOf(ubuntu.prootExecutable().absolutePath) + ubuntu.commandArguments(command, args, project)
        ).directory(project).redirectErrorStream(true).redirectOutput(output)
            .apply { ubuntu.configureProot(this) }.start()

        WorkspaceCommandInput.writeAndClose(process, WorkspaceCommandInput.encode(stdin))
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw AssertionError("$command timed out after $timeoutSeconds seconds")
        }
        val result = output.takeIf { it.isFile }?.readText().orEmpty()
        output.delete()
        assertTrue("$command failed with exit ${process.exitValue()}: $result", process.exitValue() == 0)
        return result
    }
}
