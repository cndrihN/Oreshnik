package com.cndrih.oreshnik.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OreshnikAnimatedLogoAssetTest {
    @Test
    fun bundledAnimationPreservesTheSuppliedIconArtwork() {
        val asset = listOf(
            File("src/main/res/raw/oreshnik_cat_robot.json"),
            File("app/src/main/res/raw/oreshnik_cat_robot.json")
        ).firstOrNull { it.isFile }
        assertNotNull("Bundled Oreshnik Lottie asset is missing", asset)

        val composition = JSONObject(requireNotNull(asset).readText(Charsets.UTF_8))
        assertEquals(512, composition.getInt("w"))
        assertEquals(512, composition.getInt("h"))
        assertEquals(30.0, composition.getDouble("fr"), 0.0)
        assertEquals(90.0, composition.getDouble("op"), 0.0)
        assertEquals(0, composition.getJSONArray("assets").length())

        val layers = composition.getJSONArray("layers")
        assertEquals(5, layers.length())
        for (index in 0 until 4) {
            val layer = layers.getJSONObject(index)
            assertEquals("Expected vector shape layer", 4, layer.getInt("ty"))
        }
        val background = layers.getJSONObject(4)
        assertEquals("White background", background.getString("nm"))
        assertEquals(1, background.getInt("ty"))
        assertEquals("#FFFFFF", background.getString("sc"))

        val names = (0 until 4).map { layers.getJSONObject(it).getString("nm") }
        assertTrue(names.any { it.contains("blink", ignoreCase = true) })
        assertTrue(names.any { it.contains("ear", ignoreCase = true) })
        assertTrue(names.any { it.contains("shell", ignoreCase = true) })
    }
}
