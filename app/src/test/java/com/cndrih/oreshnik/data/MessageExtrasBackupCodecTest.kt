package com.cndrih.oreshnik.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageExtrasBackupCodecTest {
    @Test
    fun roundTripsAllPersistedMessageExtraFields() {
        val original = MessageExtras(
            steps = listOf("note|thinking", "tool|workspace"),
            feedback = -1,
            attachments = listOf(
                Attachment(
                    path = "/private/attachments/photo.jpg",
                    kind = "image",
                    name = "photo.jpg",
                    thumb = "/private/attachments/photo.thumb.jpg",
                    videoStartMs = 12L,
                    videoEndMs = 900L,
                    metadata = "1920 x 1080; Camera model: TestCam"
                )
            ),
            seconds = 37,
            richResults = listOf(
                RichResult(
                    kind = "video",
                    title = "Demo video",
                    description = "A saved result",
                    url = "https://example.com/watch",
                    previewUrl = "https://example.com/preview.jpg",
                    sourceUrl = "https://cdn.example.com/video.mp4",
                    source = "Example",
                    mimeType = "video/mp4",
                    extension = "mp4",
                    packageName = "com.example.app",
                    localPath = "/private/workspace/video.mp4",
                    sizeBytes = 4567L,
                    searchUrl = "https://example.com/search"
                )
            ),
            contextSummary = "Older conversation continuity",
            contextSummaryThroughTimestamp = 1_700_000_000_123L
        )
        val payload = MessageExtrasBackupCodec.encode("session-42", "assistant", 1_700_000_000_456L, original) {
            it.substringAfterLast('/')
        }
        assertFalse(payload.toString().contains("/private/"))
        assertEquals("video.mp4", payload.getJSONArray("richResults").getJSONObject(0).getString("localFile"))

        val restored = MessageExtrasBackupCodec.decode(payload, "session-42") { name ->
            if (name.isBlank()) "" else "/restored/$name"
        }
        assertEquals(original.steps, restored.steps)
        assertEquals(original.feedback, restored.feedback)
        assertEquals(original.seconds, restored.seconds)
        assertEquals(original.contextSummary, restored.contextSummary)
        assertEquals(original.contextSummaryThroughTimestamp, restored.contextSummaryThroughTimestamp)
        assertEquals(original.attachments.single().copy(path="/restored/photo.jpg", thumb="/restored/photo.thumb.jpg"),
            restored.attachments.single())
        assertEquals(original.richResults.single().copy(localPath="/restored/video.mp4"), restored.richResults.single())
    }

    @Test
    fun richResultsAndContinuityAloneAreIncluded() {
        val extras = MessageExtras(richResults=listOf(RichResult(kind="file", title="Report")), contextSummary="Continuity")
        assertTrue(MessageExtrasBackupCodec.hasPortableContent(extras))
        val payload = MessageExtrasBackupCodec.encode("s","assistant",5L,extras) { it }
        assertEquals("Report", payload.getJSONArray("richResults").getJSONObject(0).getString("title"))
        assertEquals("Continuity", payload.getString("contextSummary"))
    }

    @Test
    fun rejectsTooManyRichResults() {
        val invalid = JSONObject().put("role","assistant").put("createdAt",1L)
            .put("richResults",org.json.JSONArray().apply { repeat(25) { put(JSONObject().put("title","r")) } })
        val error = runCatching { MessageExtrasBackupCodec.validate(invalid) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error?.message.orEmpty().contains("rich results"))
    }
}
