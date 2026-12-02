package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Test

class RichResultTest {
    @Test
    fun commonMediaTypesAreRecognized() {
        assertEquals("image", RichResult.kindFor("jpg", ""))
        assertEquals("video", RichResult.kindFor("mp4", ""))
        assertEquals("audio", RichResult.kindFor("mp3", ""))
    }

    @Test
    fun fileExtensionsMapToUsefulMimeTypes() {
        assertEquals("application/pdf", RichResult.mimeFor("pdf"))
        assertEquals("application/vnd.android.package-archive", RichResult.mimeFor("apk"))
        assertEquals("audio/mpeg", RichResult.mimeFor("mp3"))
    }
}
