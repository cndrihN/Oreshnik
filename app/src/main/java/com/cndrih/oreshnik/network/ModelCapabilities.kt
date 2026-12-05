package com.cndrih.oreshnik.network

import com.cndrih.oreshnik.data.AgentPreferences

/**
 * Which input types a model accepts. Text is always supported. Image and audio support is auto-detected from the
 * model id (OpenAI-compatible /models endpoints rarely report it) and can be forced on or off in Settings.
 * Media is only sent as OpenAI-style content parts (`image_url`, `input_audio`) to models that accept it;
 * text-only models receive plain string content, which avoids "multimodal processing is not enabled" errors.
 */
object ModelCapabilities {
    private val visionHints = listOf(
        "gpt-4o", "gpt-4.1", "gpt-4-turbo", "gpt-4-vision", "gpt-5", "chatgpt-4o", "o1", "o3", "o4",
        "vision", "-vl", "vl-", "_vl", "llava", "pixtral", "gemini", "claude", "llama-4", "llama-3.2-11b", "llama-3.2-90b",
        "qwen-vl", "qwen2-vl", "qwen2.5-vl", "qwen3-vl", "omni", "internvl", "minicpm-v", "molmo", "phi-3.5-vision",
        "phi-4-multimodal", "gemma-3", "gemma3", "grok-4", "grok-2-vision", "mistral-small-3", "mistral-medium", "kimi-vl",
        "glm-4v", "step-1v", "multimodal", "paligemma", "nemotron-nano-vl", "nemotron-vl", "cosmos-reason"
    )
    private val audioHints = listOf(
        "audio", "gpt-4o-realtime", "gemini", "omni", "voxtral", "phi-4-multimodal", "qwen2-audio", "qwen-audio", "ultravox"
    )
    private val textOnlyOverrides = listOf("o1-mini", "o1-preview", "o3-mini", "gpt-4o-mini-transcribe", "embedding", "whisper", "tts")
    // These are whole model-id tokens, not substrings. For example, "reasoner" contains
    // the letters "ner" but is still a generative chat model.
    private val nonGenerativeModelTokens = setOf(
        "embed", "embedding", "retriever", "rerank", "cross", "encoder",
        "classifier", "gliner", "pii", "ner"
    )

    /** Embedding/retrieval/ranking endpoints cannot generate a chat response, even in forced media mode. */
    fun isGenerativeChatModel(model: String): Boolean {
        val tokens = model.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        return tokens.isNotEmpty() && tokens.none { it in nonGenerativeModelTokens }
    }

    fun detectVision(model: String): Boolean {
        val id = model.lowercase()
        if (!isGenerativeChatModel(id) || textOnlyOverrides.any { id.contains(it) }) return false
        return visionHints.any { id.contains(it) }
    }

    fun detectAudio(model: String): Boolean {
        val id = model.lowercase()
        if (!isGenerativeChatModel(id) || textOnlyOverrides.any { id.contains(it) }) return false
        return audioHints.any { id.contains(it) }
    }

    fun supportsVision(prefs: AgentPreferences, model: String): Boolean = when (prefs.visionMode) {
        "on" -> isGenerativeChatModel(model)
        "off" -> false
        else -> detectVision(model)
    }

    fun supportsAudio(prefs: AgentPreferences, model: String): Boolean = when (prefs.audioMode) {
        "on" -> isGenerativeChatModel(model)
        "off" -> false
        else -> detectAudio(model)
    }

    /** Short chip label such as "Text · Vision". */
    fun label(prefs: AgentPreferences, model: String): String = buildList {
        add("Text")
        if (supportsVision(prefs, model)) add("Vision")
        if (supportsAudio(prefs, model)) add("Audio")
    }.joinToString(" · ")
}
