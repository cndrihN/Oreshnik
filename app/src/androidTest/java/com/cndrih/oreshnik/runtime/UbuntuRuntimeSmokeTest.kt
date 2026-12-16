package com.cndrih.oreshnik.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import com.cndrih.oreshnik.tools.WorkspaceCommandInput
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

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
        ubuntu.installBundled()
        assertTrue("Ubuntu userspace did not become ready.", ubuntu.isInstalled())

        val project = File(context.filesDir, "ubuntu-runtime-smoke").apply { mkdirs() }
        val pythonVersion = run(ubuntu, context, project, "python3", listOf("--version"))
        assertTrue("Ubuntu Python is unavailable: $pythonVersion", pythonVersion.contains("Python 3"))

        val stdinPython = run(
            ubuntu, context, project, "python3", listOf("-"),
            stdin = "print('ubuntu-stdin-ok')\n"
        )
        assertTrue("Python could not execute source passed through stdin: $stdinPython",
            stdinPython.contains("ubuntu-stdin-ok"))
        val javaVersion = run(ubuntu, context, project, "java", listOf("-version"))
        assertTrue("Ubuntu Java runtime is unavailable: $javaVersion", javaVersion.contains("openjdk") || javaVersion.contains("OpenJDK"))
        val javacVersion = run(ubuntu, context, project, "javac", listOf("-version"))
        assertTrue("Ubuntu JDK compiler is unavailable: $javacVersion", javacVersion.contains("javac 21"))
        val gradleVersion = run(ubuntu, context, project, "gradle", listOf("--version"), timeoutSeconds = 120)
        assertTrue("Ubuntu Gradle 9.9.4 is unavailable: $gradleVersion", gradleVersion.contains("Gradle 9.9.4"))

        File(project, "OreshnikJdkSmoke.java").writeText(
            "public class OreshnikJdkSmoke { public static void main(String[] args) { System.out.print(\"ubuntu-jdk-ok\"); } }"
        )
        run(ubuntu, context, project, "javac", listOf("OreshnikJdkSmoke.java"))
        val javaCompileResult = run(ubuntu, context, project, "java", listOf("OreshnikJdkSmoke"))
        assertTrue("Ubuntu Java source compilation/execution failed: $javaCompileResult",
            javaCompileResult.contains("ubuntu-jdk-ok"))

        val pythonProcess = run(
            ubuntu, context, project, "python3",
            listOf("-c", "import subprocess,sys; print(sys.version_info.major); print(subprocess.check_output(['/usr/bin/env','bash','-lc','printf child-ok'], text=True))")
        )
        assertTrue(pythonProcess.contains("3"))
        assertTrue(pythonProcess.contains("child-ok"))

        run(ubuntu, context, project, "python3", listOf("-m", "venv", ".venv"))
        val venvPrefix = run(ubuntu, context, project, "python3", listOf("-c", "import sys; print(sys.prefix)"))
        assertTrue("Python did not activate the project virtual environment: $venvPrefix",
            venvPrefix.contains("/workspace/.venv"))
        val venvVersion = run(ubuntu, context, project, "python3", listOf("-m", "pip", "--version"))
        assertTrue("Project virtual environment is not functional: $venvVersion", venvVersion.contains("pip"))

        run(ubuntu, context, project, "apt-get", listOf("update"), timeoutSeconds = 300)
        run(ubuntu, context, project, "apt-get",
            listOf("upgrade", "-y", "--no-install-recommends"), timeoutSeconds = 600)
        run(ubuntu, context, project, "apt-get",
            listOf("install", "-y", "--no-install-recommends", "tree"), timeoutSeconds = 240)
        val treeVersion = run(ubuntu, context, project, "tree", listOf("--version"))
        assertTrue("APT-installed command was not executable: $treeVersion", treeVersion.contains("tree"))
        val jadxVersion = run(ubuntu, context, project, "jadx", listOf("--version"), timeoutSeconds = 90)
        assertTrue("Ubuntu JADX decompiler is missing: $jadxVersion", jadxVersion.contains("1.5.7") || jadxVersion.contains("jadx"))
        val apktoolVersion = run(ubuntu, context, project, "apktool", listOf("--version"), timeoutSeconds = 90)
        assertTrue("Ubuntu Apktool is missing: $apktoolVersion", apktoolVersion.contains("3.0.3") || apktoolVersion.contains("2.7.0"))
        val rizinVersion = run(ubuntu, context, project, "rizin", listOf("-v"), timeoutSeconds = 60)
        assertTrue("Ubuntu Rizin reverse-engineering tool is unavailable: $rizinVersion", rizinVersion.isNotBlank())
        val niktoVersion = run(ubuntu, context, project, "nikto", listOf("-Version"), timeoutSeconds = 60)
        assertTrue("Ubuntu Nikto scanner is missing: $niktoVersion", niktoVersion.contains("Nikto"))
        run(ubuntu, context, project, "apt-get", listOf("remove", "-y", "tree"), timeoutSeconds = 180)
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
