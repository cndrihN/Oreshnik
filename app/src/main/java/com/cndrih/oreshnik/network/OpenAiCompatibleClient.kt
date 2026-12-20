package com.cndrih.oreshnik.network
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.data.AgentPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
/**
 * Resolves an OpenAI-compatible route from a provider base URL.
 * An explicit version path segment (for example v1, v1beta, or v4) is preserved;
 * otherwise the default /v1 prefix is added. Providers with custom route layouts
 * should include their version segment in the configured base URL.
 */
internal fun resolveOpenAiCompatibleEndpoint(baseUrl: String, path: String): String {
    val base = baseUrl.trim().trimEnd('/')
    require(base.startsWith("https://") || base.startsWith("http://")) {
        "Base URL must start with http:// or https://"
    }
    val uri = runCatching { java.net.URI(base) }.getOrElse {
        throw IllegalArgumentException("Base URL is invalid.", it)
    }
    val hasVersionSegment = uri.path.orEmpty().split('/').any { segment ->
        Regex("""^v\d+[a-zA-Z0-9.-]*$""", RegexOption.IGNORE_CASE).matches(segment)
    }
    val prefix = if (hasVersionSegment) base else "$base/v1"
    return "$prefix/${path.trimStart('/')}"
}
/** A provider explicitly rejected a model or feature; callers can distinguish this from network errors. */
class ProviderHttpException(
    val statusCode: Int,
    val responseExcerpt: String
) : IOException("HTTP $statusCode: $responseExcerpt") {
    /** True only when a structured client error explicitly rejects the streaming parameter. */
    internal fun explicitlyRejectsStreamParameter(): Boolean {
        if (statusCode != 400 && statusCode != 422) return false
        val body = runCatching { JSONObject(responseExcerpt) }.getOrNull() ?: return false
        val details = body.optJSONObject("error") ?: body
        val parameter = details.optString("param").ifBlank { details.optString("parameter") }
        return parameter.equals("stream", ignoreCase = true)
    }
}

class OpenAiCompatibleClient(
    private val prefs: AgentPreferences,
    private val apiKey: () -> String,
    private val baseUrlOverride: String? = null
) {
    // callTimeout includes the entire body read and can truncate long SSE responses.
    // Disable that wall-clock deadline; readTimeout bounds only an idle gap between stream reads.
    private val http = OkHttpClient.Builder()
        .proxySelector(OreshnikProxySelector)
        .proxyAuthenticator(OreshnikProxyAuthenticator)
        .connectTimeout(25, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()
    // NVIDIA's 550B Nemotron cold-start can exceed the normal response-header idle timeout.
    // Keep the default deadline for every other model and allow this one up to five minutes.
    private val nemotronUltraHttp = http.newBuilder()
        .readTimeout(300, TimeUnit.SECONDS)
        .build()

    private fun clientForModel(model: String): OkHttpClient =
        if (model.equals("nvidia/nemotron-3-ultra-550b-a55b", ignoreCase = true)) nemotronUltraHttp else http

    private fun endpoint(path: String): String =
        resolveOpenAiCompatibleEndpoint(baseUrlOverride ?: prefs.baseUrl, path)
    private fun request(url: String) = Request.Builder().url(url).apply {
        apiKey().takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") }
    }
    suspend fun listModels(timeoutSeconds: Long = 25L): List<String> = withContext(Dispatchers.IO) {
        AppFileLogger.functionEvent("Provider", "listModels", "ENTER", "timeoutSeconds=" + timeoutSeconds)
        val timeout = timeoutSeconds.coerceIn(1L, 120L)
        val discoveryHttp = http.newBuilder()
            .callTimeout(timeout, TimeUnit.SECONDS)
            .readTimeout(timeout, TimeUnit.SECONDS)
            .build()
        discoveryHttp.newCall(request(endpoint("models")).get().build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw ProviderHttpException(response.code, body.take(500))
            val data = JSONObject(body).optJSONArray("data") ?: JSONArray()
            (0 until data.length()).mapNotNull { data.optJSONObject(it)?.optString("id") }
                .filter { it.isNotBlank() }.sorted()
        }
    }

    /** Cancellable Chat Completions request. Cancelling the calling coroutine cancels the OkHttp call. */
    suspend fun completeWithTools(
        messages: JSONArray,
        tools: JSONArray,
        modelOverride: String = "",
        reasoningOverride: String = "inherit",
        useConfiguredFallbacks: Boolean = true,
        onNotice: (String) -> Unit = {}
    ): JSONObject {
        AppFileLogger.functionEvent("Provider", "completeWithTools", "ENTER", "model=" + modelOverride.ifBlank { prefs.model } + " toolCount=" + tools.length() + " configuredFallbacks=" + useConfiguredFallbacks)
        val body = JSONObject()
            .put("model", modelOverride.ifBlank { prefs.model })
            .put("messages", messages)
        if (tools.length() > 0) {
            body.put("tools", tools)
            body.put("tool_choice", "auto")
        }
        val effort = if (reasoningOverride == "inherit") prefs.reasoningEffort else reasoningOverride
        if (effort != "none") body.put("reasoning_effort", effort)

        val configuredFallbacks = if (useConfiguredFallbacks) {
            prefs.fallbackModels.split(Regex("[,\\n;]")).map { it.trim() }
        } else emptyList()
        val candidates = (listOf(body.optString("model")) + configuredFallbacks)
            .filter { it.isNotBlank() }.distinct().take(5)
        val failures = mutableListOf<String>()
        var rejectedStreamParameter = false

        for (candidate in candidates) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val attempt = JSONObject(body.toString()).put("model", candidate)
            try {
                val message = normalizeLegacyFunctionCall(executeCompatibleCompletion(attempt, onNotice))
                if (message.optBoolean("truncated")) {
                    onNotice("The provider reached its output-token limit. The partial answer was kept; ask it to continue for the remainder.")
                }
                return message
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppFileLogger.warn("Provider", "Request to model $candidate failed (${error.javaClass.simpleName})")
                failures += "$candidate: ${error.message ?: "request failed"}"
                if (!shouldTryAnotherModel(error)) break
            }
        }
        val safeFailures = AppFileLogger.redactForDiagnostics(failures.joinToString(" | "), 900)
        AppFileLogger.error("Provider", "All configured model requests failed: " + safeFailures)
        error("All configured models failed. " + safeFailures)
    }

    /**
     * Verify that one model actually accepts an OpenAI-compatible image_url request.
     * This deliberately bypasses configured text fallbacks: a fallback success must not
     * be mistaken for the visual model being tested.
     */
    suspend fun testVisionModel(model: String, sampleImageDataUrl: String): Boolean {
        AppFileLogger.functionEvent("MediaAnalysis", "testVisionModel", "ENTER", "model=" + model + " imagePayloadLength=" + sampleImageDataUrl.length)
        require(model.isNotBlank()) { "A visual model must be selected before testing image input." }
        require(sampleImageDataUrl.startsWith("data:image/")) { "The visual capability check requires an image data URL." }
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "Inspect this image and briefly identify one clearly visible object."))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", sampleImageDataUrl)))
        val payload = JSONObject()
            .put("model", model)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", "You are checking whether image input works. Answer briefly and factually."))
                .put(JSONObject().put("role", "user").put("content", content)))
        val response = executeCompletion(payload)
        return when (val answer = response.opt("content")) {
            is String -> answer.isNotBlank()
            is JSONArray -> (0 until answer.length()).any { index ->
                answer.optJSONObject(index)?.optString("text").orEmpty().isNotBlank()
            }
            else -> false
        }
    }

    /**
     * Verify that a model actually accepts OpenAI-compatible input_audio content parts.
     * The probe uses the selected video's real extracted audio, not a model-name guess.
     */
    suspend fun testAudioModel(model: String, sampleAudioBase64: String, format: String): Boolean {
        AppFileLogger.functionEvent("MediaAnalysis", "testAudioModel", "ENTER", "model=" + model + " format=" + format + " payloadLength=" + sampleAudioBase64.length)
        require(model.isNotBlank()) { "An audio model must be selected before testing audio input." }
        require(sampleAudioBase64.isNotBlank() && format in setOf("wav", "mp3")) {
            "The audio capability check requires a WAV or MP3 payload."
        }
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text",
                "Listen to this audio and briefly report the language and one clearly audible word, sound or event."))
            .put(JSONObject().put("type", "input_audio")
                .put("input_audio", JSONObject().put("data", sampleAudioBase64).put("format", format)))
        val payload = JSONObject()
            .put("model", model)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content",
                    "You are checking whether this model can receive and understand audio. Answer briefly and factually."))
                .put(JSONObject().put("role", "user").put("content", content)))
        val response = executeCompletion(payload)
        return when (val answer = response.opt("content")) {
            is String -> answer.isNotBlank()
            is JSONArray -> (0 until answer.length()).any { index ->
                answer.optJSONObject(index)?.optString("text").orEmpty().isNotBlank()
            }
            else -> false
        }
    }

    data class CompletionProbe(val response: String, val reasoningParameterAccepted: Boolean)

    /** Send a harmless minimal completion to verify the selected model endpoint end-to-end. */
    suspend fun testCompletion(model: String, effort: String): CompletionProbe {
        require(model.isNotBlank()) { "Select a model before testing completions." }
        val payload = JSONObject()
            .put("model", model)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", "You are a connectivity test."))
                .put(JSONObject().put("role", "user").put("content", "Reply with exactly OK.")))
        if (effort != "none") payload.put("reasoning_effort", effort)
        return try {
            val message = try {
                executeCompletion(payload)
            } catch (firstError: Exception) {
                if (!rejectsReasoning(payload, firstError)) throw firstError
                val compatible = JSONObject(payload.toString()).apply { remove("reasoning_effort") }
                return CompletionProbe(executeCompletion(compatible).optString("content"), false)
            }
            CompletionProbe(message.optString("content"), effort == "none" || payload.has("reasoning_effort"))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        }
    }

    private suspend fun executeCompletion(payload: JSONObject): JSONObject {
        AppFileLogger.functionEvent("Provider", "executeCompletion", "ENTER", "model=" + payload.optString("model") + " messageCount=" + (payload.optJSONArray("messages")?.length() ?: 0))
        val call = clientForModel(payload.optString("model")).newCall(
            request(endpoint("chat/completions"))
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
        )
        val response = kotlinx.coroutines.suspendCancellableCoroutine<okhttp3.Response> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, error: java.io.IOException) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    if (continuation.isActive) continuation.resumeWith(Result.success(response))
                    else response.close()
                }
            })
        }
        // Read the body off the main thread, and cancel the call the instant the coroutine is cancelled (Stop button).
        val result = try {
            blockingRead(call) {
                response.use { r ->
                    val body = r.body?.string().orEmpty()
                    if (!r.isSuccessful) throw ProviderHttpException(r.code, body.take(500))
                    val choice = JSONObject(body).optJSONArray("choices")?.optJSONObject(0)
                        ?: error("Provider returned no assistant choice")
                    assistantMessageFromChoice(choice)
                }
            }
        } catch (cancelled: CancellationException) {
            AppFileLogger.functionEvent("Provider", "executeCompletion", "CANCELLED", "model=" + payload.optString("model"))
            throw cancelled
        } catch (failure: Exception) {
            if (failure is ProviderHttpException) {
                val excerpt = AppFileLogger.redactForDiagnostics(failure.responseExcerpt, 220)
                AppFileLogger.warn(
                    "Provider",
                    "function=executeCompletion phase=HTTP_REJECTED model=${payload.optString("model")} status=${failure.statusCode} detail=$excerpt"
                )
            } else {
                AppFileLogger.error(
                    "Provider",
                    "function=executeCompletion phase=FAILED model=" + payload.optString("model") +
                        " type=" + failure.javaClass.simpleName,
                    failure
                )
            }
            throw failure
        }
        AppFileLogger.functionEvent("Provider", "executeCompletion", "SUCCESS", "model=" + payload.optString("model"))
        return result
    }

    // ---------------------------------------------------------------------------------------------
    // Streaming (Server-Sent Events) with tool-call support
    // ---------------------------------------------------------------------------------------------

    private class OpenedCall(val call: okhttp3.Call, val response: okhttp3.Response)
    private class PartialCall { var id = ""; var name = ""; val args = StringBuilder() }

    private data class StructuredProviderError(
        val status: Int,
        val code: String,
        val parameter: String,
        val message: String
    )

    private fun structuredProviderError(error: Exception): StructuredProviderError? {
        val httpError = error as? ProviderHttpException ?: return null
        if (httpError.statusCode !in setOf(400, 422)) return null
        val root = runCatching { JSONObject(httpError.responseExcerpt) }.getOrNull() ?: return null
        val body = root.optJSONObject("error") ?: root
        return StructuredProviderError(
            httpError.statusCode,
            body.optString("code").lowercase(),
            body.optString("param").lowercase(),
            body.optString("message").trim()
        )
    }

    private fun rejectsReasoning(payload: JSONObject, error: Exception): Boolean {
        if (!payload.has("reasoning_effort")) return false
        val providerError = structuredProviderError(error) ?: return false
        if (providerError.parameter == "reasoning_effort") return true
        val exactMessage = Regex(
            """^(?:unknown parameter|unsupported parameter|unrecognized request argument supplied):?\s*['"]?reasoning_effort['"]?$""",
            RegexOption.IGNORE_CASE
        )
        return providerError.code in setOf("unsupported_parameter", "unknown_parameter") &&
            exactMessage.matches(providerError.message)
    }

    private fun rejectsTools(payload: JSONObject, error: Exception): Boolean {
        if (!payload.has("tools") && !payload.has("tool_choice") &&
            !payload.has("functions") && !payload.has("function_call")) return false
        val providerError = structuredProviderError(error) ?: return false
        if (providerError.parameter in setOf("tools", "tool_choice", "functions", "function_call")) return true
        if (providerError.code in setOf(
            "unsupported_tools", "tools_not_supported", "unsupported_tool_choice",
            "functions_not_supported", "unsupported_parameter", "unknown_parameter"
        )) {
            val exactMessage = Regex(
                """^(?:unrecognized request argument supplied:|unknown parameter:|unsupported parameter:)\s*['"]?(tools|tool_choice|functions|function_call)['"]?$""",
                RegexOption.IGNORE_CASE
            )
            return exactMessage.matches(providerError.message)
        }
        return false
    }

    private fun shouldTryAnotherModel(error: Exception): Boolean {
        val providerError = error as? ProviderHttpException ?: return true
        // Authentication, quota and other permanent 4xx errors are not model-selection failures.
        return providerError.statusCode == 408 || providerError.statusCode == 425 ||
            providerError.statusCode >= 500
    }

    private suspend fun executeCompatibleCompletion(
        payload: JSONObject,
        onNotice: (String) -> Unit = {}
    ): JSONObject {
        var attempt = JSONObject(payload.toString())
        var retriedReasoning = false
        var retriedLegacyFunctions = false
        var retriedWithoutFunctions = false
        repeat(4) {
            try {
                return executeCompletion(attempt)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                val detail = error.message.orEmpty()
                when {
                    !retriedReasoning && rejectsReasoning(attempt, error) -> {
                        retriedReasoning = true
                        AppFileLogger.warn("ProviderRetry", "Retrying completion without unsupported reasoning_effort; model=${attempt.optString("model")}; error=${AppFileLogger.redactForDiagnostics(detail, 220)}")
                        attempt.remove("reasoning_effort")
                    }
                    !retriedLegacyFunctions && attempt.has("tools") && rejectsTools(attempt, error) -> {
                        retriedLegacyFunctions = true
                        val legacy = legacyFunctionPayload(attempt)
                        if (legacy != null) {
                            AppFileLogger.warn("ProviderRetry", "Retrying completion with legacy function calling; model=${attempt.optString("model")}")
                            attempt = legacy
                            onNotice("This provider rejected the newer tools format. Retrying with legacy OpenAI functions.")
                        } else {
                            attempt.remove("tools")
                            attempt.remove("tool_choice")
                            onNotice("This endpoint does not support function calling. Continuing in normal chat mode; local tools will not be called in this turn.")
                        }
                    }
                    !retriedWithoutFunctions && rejectsTools(attempt, error) -> {
                        retriedWithoutFunctions = true
                        AppFileLogger.warn("ProviderRetry", "Retrying completion without tool calling; model=${attempt.optString("model")}")
                        onNotice("This endpoint does not support function calling. Continuing in normal chat mode; local tools will not be called in this turn.")
                        attempt.remove("tools")
                        attempt.remove("tool_choice")
                        attempt.remove("functions")
                        attempt.remove("function_call")
                    }
                    else -> throw error
                }
            }
        }
        error("Provider compatibility retries were exhausted.")
    }

    private fun legacyFunctionPayload(payload: JSONObject): JSONObject? {
        val tools = payload.optJSONArray("tools") ?: return null
        val functions = JSONArray()
        for (index in 0 until tools.length()) {
            val function = tools.optJSONObject(index)?.optJSONObject("function") ?: continue
            val name = function.optString("name").trim()
            if (name.isBlank()) continue
            functions.put(JSONObject()
                .put("name", name)
                .put("description", function.optString("description"))
                .put("parameters", function.optJSONObject("parameters") ?: JSONObject()
                    .put("type", "object").put("properties", JSONObject())))
        }
        if (functions.length() == 0) return null
        return JSONObject(payload.toString()).apply {
            remove("tools")
            remove("tool_choice")
            put("functions", functions)
            put("function_call", "auto")
        }
    }

    private suspend fun openCompatibleStream(payload: JSONObject, onNotice: (String) -> Unit): OpenedCall {
        var attempt = JSONObject(payload.toString())
        var retriedReasoning = false
        var retriedLegacyFunctions = false
        var retriedWithoutFunctions = false
        repeat(4) {
            try {
                return openStream(attempt)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                val detail = error.message.orEmpty()
                when {
                    !retriedReasoning && rejectsReasoning(attempt, error) -> {
                        retriedReasoning = true
                        AppFileLogger.warn("ProviderRetry", "Stream retry without unsupported reasoning_effort; model=${attempt.optString("model")}; error=${AppFileLogger.redactForDiagnostics(detail, 220)}")
                        attempt.remove("reasoning_effort")
                        onNotice("This provider rejected reasoning_effort. Retrying without that optional parameter.")
                    }
                    !retriedLegacyFunctions && attempt.has("tools") && rejectsTools(attempt, error) -> {
                        retriedLegacyFunctions = true
                        AppFileLogger.warn("ProviderRetry", "Stream retry using legacy function calling; model=${attempt.optString("model")}; error=${AppFileLogger.redactForDiagnostics(detail, 220)}")
                        val legacy = legacyFunctionPayload(attempt)
                        if (legacy != null) {
                            attempt = legacy
                            onNotice("This provider rejected the newer tools format. Retrying with legacy OpenAI functions.")
                        } else {
                            attempt.remove("tools")
                            attempt.remove("tool_choice")
                            onNotice("This endpoint does not support function calling. Continuing in normal chat mode; local tools will not be called in this turn.")
                        }
                    }
                    !retriedWithoutFunctions && rejectsTools(attempt, error) -> {
                        retriedWithoutFunctions = true
                        AppFileLogger.warn("ProviderRetry", "Stream retry without tool calling; model=${attempt.optString("model")}; error=${AppFileLogger.redactForDiagnostics(detail, 220)}")
                        attempt.remove("tools")
                        attempt.remove("tool_choice")
                        attempt.remove("functions")
                        attempt.remove("function_call")
                        onNotice("This endpoint does not support function calling for this model. Continuing in normal chat mode; local tools will not be called in this turn.")
                    }
                    else -> throw error
                }
            }
        }
        error("Provider compatibility retries were exhausted.")
    }

    private fun normalizeLegacyFunctionCall(message: JSONObject): JSONObject {
        if (message.optJSONArray("tool_calls")?.length()?.let { it > 0 } == true) return message
        val legacy = message.optJSONObject("function_call") ?: return message
        val name = legacy.optString("name").trim()
        if (name.isBlank()) return message
        val call = JSONObject()
            .put("id", "legacy_call_" + System.currentTimeMillis())
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", name)
                .put("arguments", legacy.optString("arguments").ifBlank { "{}" }))
        message.put("tool_calls", JSONArray().put(call))
        message.remove("function_call")
        return message
    }

    /**
     * Runs a blocking OkHttp read on Dispatchers.IO and cancels the call the moment the calling coroutine is
     * cancelled. A plain blocking read ignores coroutine cancellation, so without this Stop would wait for the network.
     */
    private suspend fun <T> blockingRead(call: okhttp3.Call, block: () -> T): T {
        try {
            return withContext(Dispatchers.IO) {
                coroutineScope {
                    val watchdog = launch { try { awaitCancellation() } finally { call.cancel() } }
                    try { block() } finally { watchdog.cancel() }
                }
            }
        } catch (io: IOException) {
            // A cancelled call surfaces as IOException("Canceled"); report it as the cancellation it really is.
            currentCoroutineContext().ensureActive()
            throw io
        }
    }

    private suspend fun openStream(payload: JSONObject): OpenedCall {
        val call = clientForModel(payload.optString("model")).newCall(
            request(endpoint("chat/completions"))
                .header("Accept", "text/event-stream")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
        )
        val response = suspendCancellableCoroutine<okhttp3.Response> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    if (continuation.isActive) continuation.resumeWith(Result.success(response))
                    else response.close()
                }
            })
        }
        if (!response.isSuccessful) {
            val detail = blockingRead(call) { response.use { it.body?.string().orEmpty() } }
            throw ProviderHttpException(response.code, detail.take(500))
        }
        return OpenedCall(call, response)
    }

    /**
     * Streaming Chat Completions with function-calling. [onToken] receives answer text as it arrives (batched to roughly
     * 60 ms, called on a background thread) and [onReasoning] receives provider reasoning text when exposed. Returns an
     * assistant message shaped like the non-streaming response (content, tool_calls, reasoning_content), so the agent
     * loop can treat both paths identically. Falls back to a normal request if the gateway rejects `stream`.
     */
    suspend fun streamWithTools(
        messages: JSONArray,
        tools: JSONArray,
        modelOverride: String = "",
        reasoningOverride: String = "inherit",
        onToken: (String) -> Unit,
        onReasoning: (String) -> Unit = {},
        onNotice: (String) -> Unit = {}
    ): JSONObject {
        AppFileLogger.functionEvent("Provider", "streamWithTools", "ENTER", "model=" + modelOverride.ifBlank { prefs.model } + " toolCount=" + tools.length())
        var emitted = false
        val tracked: (String) -> Unit = { emitted = true; onToken(it) }
        return try {
            streamOnce(messages, tools, modelOverride, reasoningOverride, tracked, onReasoning, onNotice)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.warn("Provider", "Streaming request failed (${error.javaClass.simpleName}); evaluating compatibility fallback.")
            // Text-only servers (for example NVIDIA-hosted Nemotron) refuse image_url / input_audio parts with
            // "multimodal processing is not enabled". Retry once with the media replaced by short text notes.
            if (emitted || !hasMedia(messages) || !isMediaRejection(error.message.orEmpty())) throw error
            AppFileLogger.warn("Provider", "Selected model rejected multimodal input; retrying with media removed.")
            onNotice("This model doesn't accept images or audio, so the request was retried as text only.")
            streamOnce(stripMedia(messages), tools, modelOverride, reasoningOverride, tracked, onReasoning, onNotice)
        }
    }

    private fun hasMedia(messages: JSONArray): Boolean {
        for (i in 0 until messages.length()) if (messages.optJSONObject(i)?.opt("content") is JSONArray) return true
        return false
    }

    private fun isMediaRejection(detail: String): Boolean {
        val d = detail.lowercase()
        return d.contains("multimodal") || d.contains("image_url") || d.contains("input_audio") ||
            d.contains("does not support image") || d.contains("does not support vision") ||
            d.contains("does not support audio") || d.contains("unsupported content type") ||
            d.contains("only text") || d.contains("text-only") || d.contains("expected string") && d.contains("content")
    }

    /** Copy of [messages] where every content-parts array becomes a plain string. */
    private fun stripMedia(messages: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until messages.length()) {
            val original = messages.getJSONObject(i)
            val copy = JSONObject(original.toString())
            val parts = original.opt("content") as? JSONArray
            if (parts != null) {
                val text = StringBuilder()
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    when (part.optString("type")) {
                        "text" -> { if (text.isNotEmpty()) text.append("\n\n"); text.append(part.optString("text")) }
                        "image_url" -> text.append("\n[An image was attached but this model cannot view images.]")
                        "input_audio" -> text.append("\n[Audio was attached but this model cannot hear audio.]")
                    }
                }
                copy.put("content", text.toString())
            }
            out.put(copy)
        }
        return out
    }

    private suspend fun streamOnce(
        messages: JSONArray,
        tools: JSONArray,
        modelOverride: String = "",
        reasoningOverride: String = "inherit",
        onToken: (String) -> Unit,
        onReasoning: (String) -> Unit = {},
        onNotice: (String) -> Unit = {}
    ): JSONObject {
        val body = JSONObject()
            .put("model", modelOverride.ifBlank { prefs.model })
            .put("messages", messages)
            .put("stream", true)
        if (tools.length() > 0) {
            body.put("tools", tools)
            body.put("tool_choice", "auto")
        }
        val effort = if (reasoningOverride == "inherit") prefs.reasoningEffort else reasoningOverride
        if (effort != "none") body.put("reasoning_effort", effort)

        val candidates = (listOf(body.optString("model")) +
            prefs.fallbackModels.split(Regex("[,\\n;]")).map { it.trim() })
            .filter { it.isNotBlank() }.distinct().take(5)
        val failures = mutableListOf<String>()

        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            AppFileLogger.functionEvent("ProviderFallback", "openStreamCandidate", "START", "model=$candidate")
            val attempt = JSONObject(body.toString()).put("model", candidate)
            val opened = try {
                openCompatibleStream(attempt, onNotice)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ProviderHttpException && failure.explicitlyRejectsStreamParameter()) {
                    rejectedStreamParameter = true
                }
                AppFileLogger.warn("ProviderFallback", "Streaming candidate failed model=$candidate type=${failure.javaClass.simpleName}: ${AppFileLogger.redactForDiagnostics(failure.message ?: "request failed", 300)}", failure)
                failures += "$candidate: ${failure.message ?: "request failed"}"
                if (!shouldTryAnotherModel(failure)) break
                continue
            }
            AppFileLogger.functionEvent("ProviderFallback", "openStreamCandidate", "CONNECTED", "model=$candidate")
            // A 200 SSE response can still contain an in-stream error. Retry another model only
            // before any visible content/reasoning is emitted, otherwise switching duplicates output.
            var candidateEmitted = false
            try {
                return normalizeLegacyFunctionCall(readStream(
                    opened,
                    onToken = { chunk -> candidateEmitted = true; onToken(chunk) },
                    onReasoning = { chunk -> candidateEmitted = true; onReasoning(chunk) },
                    onNotice = onNotice
                ))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ProviderHttpException && failure.explicitlyRejectsStreamParameter()) {
                    rejectedStreamParameter = true
                }
                if (candidateEmitted) throw failure
                val safeDetail = AppFileLogger.redactForDiagnostics(failure.message ?: "stream failed", 300)
                AppFileLogger.warn("ProviderFallback", "Stream failed before output model=$candidate type=${failure.javaClass.simpleName}: $safeDetail", failure)
                failures += "$candidate: $safeDetail"
                if (!shouldTryAnotherModel(failure)) break
            }
        }
        if (rejectedStreamParameter) {
            val message = completeWithTools(messages, tools, modelOverride, reasoningOverride, onNotice = onNotice)
            val text = message.text("content")
            if (text.isNotEmpty()) onToken(text)
            return message
        }
        val safeFailures = AppFileLogger.redactForDiagnostics(failures.joinToString(" | "), 900)
        AppFileLogger.error("ProviderFallback", "All configured streaming models failed: " + safeFailures)
        error("All configured streaming models failed. " + safeFailures)
    }

    private suspend fun readStream(
        opened: OpenedCall,
        onToken: (String) -> Unit,
        onReasoning: (String) -> Unit,
        onNotice: (String) -> Unit
    ): JSONObject =
        blockingRead(opened.call) {
            val content = StringBuilder()
            val reasoning = StringBuilder()
            val calls = java.util.TreeMap<Int, PartialCall>()
            val toolIndexesById = mutableMapOf<String, Int>()
            val activeToolIndexByProviderIndex = mutableMapOf<Int, Int>()
            val pendingText = StringBuilder()
            val pendingReasoning = StringBuilder()
            fun flush() {
                if (pendingText.isNotEmpty()) { onToken(pendingText.toString()); pendingText.setLength(0) }
                if (pendingReasoning.isNotEmpty()) { onReasoning(pendingReasoning.toString()); pendingReasoning.setLength(0) }
            }
            var receivedDone = false
            var finishReason: String? = null
            opened.response.use { r ->
                if (r.header("Content-Type").orEmpty().contains("json", ignoreCase = true)) {
                    // The gateway ignored stream=true and returned an ordinary completion.
                    val choice = JSONObject(r.body?.string().orEmpty()).optJSONArray("choices")
                        ?.optJSONObject(0) ?: error("Provider returned no assistant choice")
                    val message = assistantMessageFromChoice(choice)
                    val normalized = normalizeLegacyFunctionCall(message)
                    if (normalized.optBoolean("truncated")) {
                        onNotice("The provider reached its output-token limit. The partial answer was kept; ask it to continue for the remainder.")
                    }
                    val text = normalized.text("content")
                    if (text.isNotEmpty()) onToken(text)
                    return@blockingRead normalized
                }
                val source = r.body?.source() ?: error("Empty response stream")
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty()) continue
                    if (data == "[DONE]") {
                        receivedDone = true
                        break
                    }
                    val json = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    json.optJSONObject("error")?.let { err ->
                        val message = err.optString("message").ifBlank { err.toString() }
                        val metadata = listOf(
                            err.optString("type").takeIf { it.isNotBlank() }?.let { "type=$it" },
                            err.optString("code").takeIf { it.isNotBlank() }?.let { "code=$it" },
                            err.optString("param").takeIf { it.isNotBlank() }?.let { "param=$it" }
                        ).filterNotNull().joinToString(", ")
                        val status = err.optInt("status", err.optInt("status_code", 400))
                            .takeIf { it in 400..599 } ?: 400
                        throw ProviderHttpException(status, JSONObject().put("error", err).toString().take(500))
                    }
                    val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: continue
                    (choice.opt("finish_reason") as? String)?.takeIf { it.isNotBlank() }?.let { finishReason = it }
                    val delta = choice.optJSONObject("delta") ?: JSONObject()
                    val piece = delta.text("content")
                    if (piece.isNotEmpty()) { content.append(piece); pendingText.append(piece) }
                    val thought = delta.text("reasoning_content").ifEmpty { delta.text("reasoning") }
                    if (thought.isNotEmpty()) { reasoning.append(thought); pendingReasoning.append(thought) }
                    val legacyFunction = delta.optJSONObject("function_call")
                    if (legacyFunction != null) {
                        val partial = calls.getOrPut(0) { PartialCall() }
                        val name = legacyFunction.text("name")
                        if (name.isNotEmpty() && partial.name.isEmpty()) partial.name = name
                        partial.args.append(legacyFunction.text("arguments"))
                    }
                    val toolDeltas = delta.optJSONArray("tool_calls")
                    if (toolDeltas != null) {
                        for (i in 0 until toolDeltas.length()) {
                            val tc = toolDeltas.optJSONObject(i) ?: continue
                            val id = tc.text("id")
                            val providerIndex = if (tc.has("index") && !tc.isNull("index")) {
                                tc.optInt("index")
                            } else {
                                activeToolIndexByProviderIndex.keys.maxOrNull()?.plus(1) ?: 0
                            }
                            val index = if (id.isNotEmpty()) {
                                toolIndexesById[id] ?: run {
                                    val previousIndex = activeToolIndexByProviderIndex[providerIndex]
                                    val previous = previousIndex?.let { calls[it] }
                                    val allocated = if (previous == null || previous.id.isBlank() || previous.id == id) {
                                        previousIndex ?: providerIndex
                                    } else {
                                        (calls.lastKeyOrNull() ?: -1) + 1
                                    }
                                    toolIndexesById[id] = allocated
                                    activeToolIndexByProviderIndex[providerIndex] = allocated
                                    allocated
                                }
                            } else {
                                activeToolIndexByProviderIndex[providerIndex] ?: providerIndex
                            }
                            val partial = calls.getOrPut(index) { PartialCall() }
                            if (id.isNotEmpty()) partial.id = id
                            tc.optJSONObject("function")?.let { fn ->
                                val name = fn.text("name")
                                if (name.isNotEmpty() && partial.name.isEmpty()) partial.name = name
                                partial.args.append(fn.text("arguments"))
                            }
                        }
                    }
                    // Flush every SSE event so a final delta is visible even if the provider pauses
                    // before sending the next line.
                    flush()
                }
            }
            flush()
            val truncated = finishReason.equals("length", ignoreCase = true)
            if (truncated) {
                onNotice("The provider reached its output-token limit. The partial answer was kept; ask it to continue for the remainder.")
            }
            if (!receivedDone && finishReason.isNullOrBlank()) {
                throw IOException("Provider stream ended before a finish_reason or [DONE] marker was received; the response may be truncated.")
            }
            val message = JSONObject().put("role", "assistant").put("content", content.toString())
            finishReason?.let { message.put("finish_reason", it) }
            if (truncated) message.put("truncated", true).put("truncation_reason", "output_token_limit")
            if (!truncated && calls.isNotEmpty()) {
                val array = JSONArray()
                calls.values.forEachIndexed { position, c ->
                    array.put(JSONObject()
                        .put("id", c.id.ifBlank { "call_${System.currentTimeMillis()}_$position" })
                        .put("type", "function")
                        .put("function", JSONObject().put("name", c.name).put("arguments", c.args.toString().ifBlank { "{}" })))
                }
                message.put("tool_calls", array)
            }
            if (reasoning.isNotEmpty()) message.put("reasoning_content", reasoning.toString())
            normalizeLegacyFunctionCall(message)
        }
}

/** org.json returns the string "null" for JSON null; streaming deltas use null constantly, so read them safely. */
private fun assistantMessageFromChoice(choice: JSONObject): JSONObject {
    val finishReason = (choice.opt("finish_reason") as? String)?.takeIf { it.isNotBlank() }
    val message = choice.optJSONObject("message") ?: error("Provider returned no assistant message")
    finishReason?.let { message.put("finish_reason", it) }
    if (finishReason.equals("length", ignoreCase = true)) {
        message.remove("tool_calls")
        message.remove("function_call")
        message.put("truncated", true).put("truncation_reason", "output_token_limit")
    }
    return message
}

private fun java.util.TreeMap<Int, *>.lastKeyOrNull(): Int? = if (isEmpty()) null else lastKey()

private fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name)
