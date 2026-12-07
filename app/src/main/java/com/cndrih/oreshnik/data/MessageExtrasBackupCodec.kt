package com.cndrih.oreshnik.data

import org.json.JSONArray
import org.json.JSONObject

/** Pure JSON codec for complete message extras metadata; files themselves are carried separately. */
internal object MessageExtrasBackupCodec {
    fun hasPortableContent(extras: MessageExtras): Boolean =
        extras.steps.isNotEmpty() ||
            extras.feedback != 0 ||
            extras.attachments.isNotEmpty() ||
            extras.seconds != 0 ||
            extras.richResults.isNotEmpty() ||
            extras.contextSummary.isNotBlank() ||
            extras.contextSummaryThroughTimestamp != 0L

    fun encode(
        sessionId: String,
        role: String,
        createdAt: Long,
        extras: MessageExtras,
        fileName: (String) -> String
    ): JSONObject {
        val attachments = JSONArray().apply {
            extras.attachments.forEach { item ->
                put(JSONObject()
                    .put("kind", item.kind)
                    .put("name", item.name)
                    .put("file", fileName(item.path))
                    .put("thumb", fileName(item.thumb))
                    .put("videoStartMs", item.videoStartMs)
                    .put("videoEndMs", item.videoEndMs)
                    .put("metadata", item.metadata.take(8_000)))
            }
        }
        val richResults = JSONArray().apply {
            extras.richResults.take(24).forEach { item ->
                put(JSONObject()
                    .put("kind", item.kind)
                    .put("title", item.title.take(2_000))
                    .put("description", item.description.take(4_000))
                    .put("url", item.url.take(4_000))
                    .put("previewUrl", item.previewUrl.take(4_000))
                    .put("sourceUrl", item.sourceUrl.take(4_000))
                    .put("source", item.source.take(500))
                    .put("mimeType", item.mimeType.take(300))
                    .put("extension", item.extension.take(40))
                    .put("packageName", item.packageName.take(300))
                    .put("localFile", fileName(item.localPath))
                    .put("sizeBytes", item.sizeBytes.coerceAtLeast(0L))
                    .put("searchUrl", item.searchUrl.take(4_000)))
            }
        }
        return JSONObject()
            .put("sessionId", sessionId)
            .put("role", role)
            .put("createdAt", createdAt)
            .put("steps", JSONArray(extras.steps.takeLast(120)))
            .put("feedback", extras.feedback.coerceIn(-1, 1))
            .put("seconds", extras.seconds.coerceAtLeast(0))
            .put("attachments", attachments)
            .put("richResults", richResults)
            .put("contextSummary", extras.contextSummary.take(6_000))
            .put("contextSummaryThroughTimestamp", extras.contextSummaryThroughTimestamp)
    }

    fun validate(item: JSONObject) {
        require(item.optString("role") in setOf("user", "assistant")) { "Invalid extras record" }
        require(item.has("createdAt")) { "Invalid extras record" }
        if (item.has("sessionId")) require(item.optString("sessionId").isNotBlank()) { "Invalid extras record" }
        require((item.optJSONArray("steps")?.length() ?: 0) <= 120) { "Extras record contains too many timeline steps" }
        require((item.optJSONArray("attachments")?.length() ?: 0) <= 256) { "Extras record contains too many attachments" }
        require((item.optJSONArray("richResults")?.length() ?: 0) <= 24) { "Extras record contains too many rich results" }
        require(item.optString("contextSummary").length <= 6_000) { "Extras context summary exceeds its size limit" }
    }

    fun decode(item: JSONObject, sessionId: String, resolveFile: (String) -> String): MessageExtras {
        validate(item)
        val attachments = item.optJSONArray("attachments")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { attachment ->
                    Attachment(
                        path = resolveFile(attachment.optString("file")),
                        kind = attachment.optString("kind"),
                        name = attachment.optString("name"),
                        thumb = resolveFile(attachment.optString("thumb")),
                        videoStartMs = attachment.optLong("videoStartMs", 0L),
                        videoEndMs = attachment.optLong("videoEndMs", -1L),
                        metadata = attachment.optString("metadata").take(8_000)
                    )
                }
            }
        }.orEmpty()
        val richResults = item.optJSONArray("richResults")?.let { array ->
            (0 until minOf(array.length(), 24)).mapNotNull { index ->
                array.optJSONObject(index)?.let { result ->
                    RichResult(
                        kind = result.optString("kind", "file"),
                        title = result.optString("title"),
                        description = result.optString("description"),
                        url = result.optString("url"),
                        previewUrl = result.optString("previewUrl"),
                        sourceUrl = result.optString("sourceUrl"),
                        source = result.optString("source"),
                        mimeType = result.optString("mimeType"),
                        extension = result.optString("extension"),
                        packageName = result.optString("packageName"),
                        localPath = resolveFile(result.optString("localFile")),
                        sizeBytes = result.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                        searchUrl = result.optString("searchUrl")
                    )
                }
            }
        }.orEmpty()
        val steps = item.optJSONArray("steps")?.let { array ->
            (0 until array.length()).map { array.optString(it) }.takeLast(120)
        }.orEmpty()
        return MessageExtras(
            steps = steps,
            feedback = item.optInt("feedback", 0).coerceIn(-1, 1),
            attachments = attachments,
            seconds = item.optInt("seconds", 0).coerceAtLeast(0),
            richResults = richResults,
            contextSummary = item.optString("contextSummary").take(6_000),
            contextSummaryThroughTimestamp = item.optLong("contextSummaryThroughTimestamp", 0L)
        )
    }
}
