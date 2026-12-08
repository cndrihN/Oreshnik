package com.cndrih.oreshnik.data
import android.content.Context
class AgentPreferences(context: Context) {
    private val p = context.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
    var baseUrl: String get() = p.getString("base_url", "https://api.openai.com/v1") ?: "https://api.openai.com/v1"
        set(v) { p.edit().putString("base_url", v.trim().trimEnd('/')).apply() }
    var model: String get() = p.getString("model", "") ?: ""
        set(v) { p.edit().putString("model", v).apply() }
    var reasoningEffort: String get() = p.getString("reasoning_effort", "medium") ?: "medium"
        set(v) { p.edit().putString("reasoning_effort", v).apply() }
    /** Maximum model/tool rounds per task. The default is 5,000; users can lower it in Settings. */
    var maxAgentSteps: Int
        get() = p.getInt("max_agent_steps", 5_000).coerceIn(12, 5_000)
        set(v) { p.edit().putInt("max_agent_steps", v.coerceIn(12, 5_000)).apply() }
    /** Per-message attachment count, editable in Settings. */
    var maxChatAttachments: Int
        get() = p.getInt("max_chat_attachments", 8).coerceIn(1, 8)
        set(v) { p.edit().putInt("max_chat_attachments", v.coerceIn(1, 8)).apply() }
    /** Per-file attachment size in MiB, editable in Settings. */
    var maxChatAttachmentSizeMb: Int
        get() = p.getInt("max_chat_attachment_size_mb", 500).coerceIn(1, 500)
        set(v) { p.edit().putInt("max_chat_attachment_size_mb", v.coerceIn(1, 500)).apply() }
    /** Maximum simultaneous text-only subagent requests in one swarm; phone-safe default is 3. */
    var maxConcurrentSubagents: Int
        get() = p.getInt("max_concurrent_subagents", 3).coerceIn(1, 64)
        set(v) { p.edit().putInt("max_concurrent_subagents", v.coerceIn(1, 64)).apply() }
    /** Automatically adapt child-process worker counts and release disposable caches under RAM pressure. */
    var autoResourceManagementEnabled: Boolean
        get() = p.getBoolean("auto_resource_management_enabled", true)
        set(v) { p.edit().putBoolean("auto_resource_management_enabled", v).apply() }
    /** Enable evidence-based image identification using local image analysis, vision models and search tools. */
    var advancedImageVerificationEnabled: Boolean
        get() = p.getBoolean("advanced_image_verification_enabled", false)
        set(v) { p.edit().putBoolean("advanced_image_verification_enabled", v).apply() }
    /** Rebuild and safely retry eligible read-only local tools after an unexpected execution exception. */
    var autoRepairToolsEnabled: Boolean
        get() = p.getBoolean("auto_repair_tools_enabled", true)
        set(v) { p.edit().putBoolean("auto_repair_tools_enabled", v).apply() }
    /** Compact older chat history and retry on an explicit model context-window overflow. */
    var autoSummarizeContextOnLimit: Boolean
        get() = p.getBoolean("auto_summarize_context_on_limit", true)
        set(v) { p.edit().putBoolean("auto_summarize_context_on_limit", v).apply() }
    var systemPrompt: String get() = p.getString("system_prompt", "You are a helpful AI assistant.") ?: "You are a helpful AI assistant."
        set(v) { p.edit().putString("system_prompt", v).apply() }
    var fallbackModels: String get() = p.getString("fallback_models", "") ?: ""
        set(v) { p.edit().putString("fallback_models", v).apply() }
    /** When on, web_search / web_fetch function tools are sent to the model with every request. */
    var webSearchEnabled: Boolean
        get() = p.getBoolean("web_search_enabled", false)
        set(v) { p.edit().putBoolean("web_search_enabled", v).apply() }
    /** Model input capabilities: "auto" (detect from the model id), "on" or "off". */
    var visionMode: String get() = p.getString("vision_mode", "auto") ?: "auto"
        set(v) { p.edit().putString("vision_mode", v).apply() }
    var audioMode: String get() = p.getString("audio_mode", "auto") ?: "auto"
        set(v) { p.edit().putString("audio_mode", v).apply() }
    /** Master switch for the user-started floating interview assistant. Disabled by default. */
    var aiInterviewAssistantEnabled: Boolean
        get() = p.getBoolean("ai_interview_assistant_enabled", false)
        set(v) { p.edit().putBoolean("ai_interview_assistant_enabled", v).apply() }
    /** Allows live microphone chunks to be sent to an audio-capable model during an explicit session. */
    var aiInterviewAudioEnabled: Boolean
        get() = p.getBoolean("ai_interview_audio_enabled", false)
        set(v) { p.edit().putBoolean("ai_interview_audio_enabled", v).apply() }
    /** Allows screenshots of the currently visible screen to be sent to a vision model on request. */
    var aiScreenObservationEnabled: Boolean
        get() = p.getBoolean("ai_screen_observation_enabled", false)
        set(v) { p.edit().putBoolean("ai_screen_observation_enabled", v).apply() }
    /** Allows starting a user-approved MediaProjection screen recording session. */
    var aiScreenRecordingEnabled: Boolean
        get() = p.getBoolean("ai_screen_recording_enabled", false)
        set(v) { p.edit().putBoolean("ai_screen_recording_enabled", v).apply() }
    var rootAccessEnabled: Boolean
        get() = p.getBoolean("root_access_enabled", false)
        set(v) { p.edit().putBoolean("root_access_enabled", v).apply() }
    private val toolPrefs = context.getSharedPreferences("tool_categories", Context.MODE_PRIVATE)
    fun isToolCategoryEnabled(category: String): Boolean = toolPrefs.getBoolean(category, true)
    fun setToolCategoryEnabled(category: String, enabled: Boolean) { toolPrefs.edit().putBoolean(category, enabled).apply() }
    var firstRunSetupComplete: Boolean
        get() = p.getBoolean("first_run_setup_complete", false)
        set(v) { p.edit().putBoolean("first_run_setup_complete", v).apply() }
    /** One automatic extraction attempt per installed APK build; manual repair remains available. */
    var runtimeInstallAttemptVersion: String
        get() = p.getString("runtime_install_attempt_version", "").orEmpty()
        set(v) { p.edit().putString("runtime_install_attempt_version", v).apply() }
    var runtimeInstallSuccessVersion: String
        get() = p.getString("runtime_install_success_version", "").orEmpty()
        set(v) { p.edit().putString("runtime_install_success_version", v).apply() }
    var runtimeInstallState: String
        get() = p.getString("runtime_install_state", "").orEmpty()
        set(v) { p.edit().putString("runtime_install_state", v).apply() }
    var darkTheme: Boolean get() = p.getBoolean("dark_theme", false)
        set(v) { p.edit().putBoolean("dark_theme", v).apply() }
    /** 0 = follow system, 1 = light, 2 = dark. Existing installs keep whatever they had chosen before. */
    var themeMode: Int
        get() = p.getInt("theme_mode", if (p.contains("dark_theme")) (if (p.getBoolean("dark_theme", false)) 2 else 1) else 0)
        set(v) { p.edit().putInt("theme_mode", v).apply() }
    /** Optional name shown in the home greeting, e.g. "Afternoon, Sam". */
    var displayName: String get() = p.getString("display_name", "") ?: ""
        set(v) { p.edit().putString("display_name", v.trim()).apply() }
}
