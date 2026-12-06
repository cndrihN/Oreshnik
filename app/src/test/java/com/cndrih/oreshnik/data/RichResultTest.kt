package com.cndrih.oreshnik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import java.nio.file.Files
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
    @Test
    fun localPreviewAcceptsBrowserCapturesButRejectsSiblingPathTraversal() {
        val temp = Files.createTempDirectory("oreshnik-rich-result").toFile()
        try {
            val allowed = File(temp, "browser-captures").apply { mkdirs() }
            val captured = File(allowed, "website.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val sibling = File(temp, "browser-captures-escape").apply { mkdirs() }
            val escaped = File(sibling, "outside.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

            assertTrue(RichResult.isFileInsideRoots(captured, listOf(allowed)))
            assertFalse(RichResult.isFileInsideRoots(escaped, listOf(allowed)))
            assertFalse(RichResult.isFileInsideRoots(File(allowed, "missing.jpg"), listOf(allowed)))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun localFileCardDoesNotExposePrivateAbsolutePath() {
        val temp = Files.createTempFile("oreshnik-local-image", ".jpg").toFile()
        try {
            temp.writeBytes(byteArrayOf(1, 2, 3))
            val result = RichResult.localFile(temp)!!
            assertEquals("image", result.kind)
            assertEquals("Saved locally in Oreshnik", result.description)
            assertFalse(result.description.contains(temp.parentFile.absolutePath))
        } finally {
            temp.delete()
        }
    }

}
