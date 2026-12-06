package com.cndrih.oreshnik.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EmbeddedPythonRuntimeTest {
    @Test fun executesInlinePythonAndCapturesOutput() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        val response = Python.getInstance().getModule("oreshnik_python_runner")
            .callAttr("run_command", "python", context.filesDir.absolutePath,
                JSONArray(listOf("-c", "print(2 + 2)")).toString(), 30).toString()
        val result = JSONObject(response)
        assertEquals(0, result.getInt("exit_code"))
        assertTrue(result.getString("output").contains("4"))
    }

    @Test fun reloadsEditedProjectModulesBetweenRuns() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        val project = java.io.File(context.cacheDir, "python-module-refresh-test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            java.io.File(project, "helper_module.py").writeText("VALUE = 11")
            val first = Python.getInstance().getModule("oreshnik_python_runner")
                .callAttr("run_command", "python", project.absolutePath,
                    JSONArray(listOf("-c", "import helper_module; print(helper_module.VALUE)")).toString(), 30).toString()
            assertTrue(JSONObject(first).getString("output").contains("11"))

            java.io.File(project, "helper_module.py").writeText("VALUE = 222")
            val second = Python.getInstance().getModule("oreshnik_python_runner")
                .callAttr("run_command", "python", project.absolutePath,
                    JSONArray(listOf("-c", "import helper_module; print(helper_module.VALUE)")).toString(), 30).toString()
            assertTrue(JSONObject(second).getString("output").contains("22"))
        } finally {
            project.deleteRecursively()
        }
    }

    @Test fun timeoutCannotBeSwallowedByExceptException() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        val code = listOf(
            "try:",
            "    while True: pass",
            "except Exception:",
            "    print('swallowed')"
        ).joinToString(System.lineSeparator())
        val response = Python.getInstance().getModule("oreshnik_python_runner")
            .callAttr("run_command", "python", context.filesDir.absolutePath,
                JSONArray(listOf("-c", code)).toString(), 1).toString()
        val result = JSONObject(response)
        assertEquals(124, result.getInt("exit_code"))
        assertTrue(!result.getString("output").contains("swallowed"))
    }

    @Test fun preCancelledPythonReturnsCancelledExitCode() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        val response = Python.getInstance().getModule("oreshnik_python_runner")
            .callAttr("run_command", "python", context.filesDir.absolutePath,
                JSONArray(listOf("-c", "print('must not run')")).toString(), 30, java.util.concurrent.atomic.AtomicBoolean(true)).toString()
        val result = JSONObject(response)
        assertEquals(130, result.getInt("exit_code"))
        assertTrue(!result.getString("output").contains("must not run"))
    }
    @Test fun supportsVersionAndHelpFlags() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        val runner = Python.getInstance().getModule("oreshnik_python_runner")
        listOf("--version", "-V", "--help").forEach { flag ->
            val response = runner.callAttr("run_command", "python", context.filesDir.absolutePath,
                JSONArray(listOf(flag)).toString(), 30).toString()
            val result = JSONObject(response)
            assertEquals(0, result.getInt("exit_code"))
            assertTrue(result.getString("output").isNotBlank())
        }
    }

}