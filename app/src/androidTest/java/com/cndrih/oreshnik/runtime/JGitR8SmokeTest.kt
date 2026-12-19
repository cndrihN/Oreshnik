package com.cndrih.oreshnik.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JGitR8SmokeTest {
    @Test
    fun jgitTranslationBundleLoadsThroughReleaseClassLoader() {
        val targetLoader = InstrumentationRegistry.getInstrumentation().targetContext.classLoader
        val bundleClass = targetLoader.loadClass("org.eclipse.jgit.internal.JGitText")
        val bundle = bundleClass.getMethod("get").invoke(null)

        assertNotNull("JGit's reflective translation bundle was not initialized.", bundle)
        assertEquals("R8 changed JGit's canonical bundle class name.", bundleClass.name, bundle.javaClass.name)

        val messageField = bundleClass.fields.firstOrNull { it.type == String::class.java }
        assertNotNull("JGit exposes no public translation fields to populate.", messageField)
        val message = messageField!!.get(bundle) as? String
        assertTrue("JGit translation bundle fields were not populated from resources.", !message.isNullOrBlank())
    }
}
