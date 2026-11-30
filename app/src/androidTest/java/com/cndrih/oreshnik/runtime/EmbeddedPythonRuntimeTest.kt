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
        val response = Python.getInstance().getModule("aicn_runner")
            .callAttr("run_command", "python", context.filesDir.absolutePath,
                JSONArray(listOf("-c", "print(2 + 2)")).toString(), 30).toString()
        val result = JSONObject(response)
        assertEquals(0, result.getInt("exit_code"))
        assertTrue(result.getString("output").contains("4"))
    }
}