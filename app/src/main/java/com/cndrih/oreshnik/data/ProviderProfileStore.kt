package com.cndrih.oreshnik.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ProviderProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val model: String,
    val fallbackModels: String = "",
    val reasoningEffort: String = "medium"
)

/** Stores provider configuration only. Credentials are kept separately in ApiKeyVault. */
class ProviderProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("provider_profiles_v1", Context.MODE_PRIVATE)

    fun list(): List<ProviderProfile> = runCatching {
        val items = JSONArray(prefs.getString(KEY_PROFILES, "[]"))
        (0 until items.length()).map { i ->
            val item = items.getJSONObject(i)
            ProviderProfile(
                id = item.getString("id"),
                name = item.optString("name", "Provider"),
                baseUrl = item.optString("baseUrl"),
                model = item.optString("model"),
                fallbackModels = item.optString("fallbackModels"),
                reasoningEffort = item.optString("reasoningEffort", "medium")
            )
        }
    }.getOrDefault(emptyList())

    fun activeId(): String = prefs.getString(KEY_ACTIVE, "").orEmpty()

    fun active(): ProviderProfile? = list().firstOrNull { it.id == activeId() }

    fun ensureLegacyProfile(prefs: AgentPreferences): ProviderProfile {
        active()?.let { return it }
        val profile = ProviderProfile(
            id = UUID.randomUUID().toString(),
            name = "Default provider",
            baseUrl = prefs.baseUrl,
            model = prefs.model,
            fallbackModels = prefs.fallbackModels,
            reasoningEffort = prefs.reasoningEffort
        )
        save(profile)
        setActive(profile.id)
        return profile
    }

    fun save(profile: ProviderProfile) {
        require(profile.name.isNotBlank()) { "Provider name is required" }
        require(profile.baseUrl.startsWith("https://") || profile.baseUrl.startsWith("http://")) {
            "Provider URL must start with http:// or https://"
        }
        val current = list().filterNot { it.id == profile.id }
        persist((current + profile).take(20))
    }

    fun replaceAll(profiles: List<ProviderProfile>, activeId: String) {
        require(profiles.size <= 20) { "Backup contains too many provider profiles" }
        require(profiles.map { it.id }.distinct().size == profiles.size) { "Duplicate provider profile IDs" }
        profiles.forEach { profile ->
            require(profile.id.isNotBlank() && profile.name.isNotBlank()) { "Invalid provider profile" }
            require(profile.baseUrl.startsWith("https://") || profile.baseUrl.startsWith("http://")) { "Invalid provider URL" }
        }
        persist(profiles)
        val selected = profiles.firstOrNull { it.id == activeId }?.id ?: profiles.firstOrNull()?.id.orEmpty()
        prefs.edit().putString(KEY_ACTIVE, selected).apply()
    }

    fun setActive(id: String) {
        require(list().any { it.id == id }) { "Provider profile not found" }
        prefs.edit().putString(KEY_ACTIVE, id).apply()
    }

    fun delete(id: String) {
        val remaining = list().filterNot { it.id == id }
        persist(remaining)
        if (activeId() == id) prefs.edit().putString(KEY_ACTIVE, remaining.firstOrNull()?.id.orEmpty()).apply()
    }

    private fun persist(profiles: List<ProviderProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(JSONObject()
                .put("id", profile.id)
                .put("name", profile.name.take(80))
                .put("baseUrl", profile.baseUrl.trim().trimEnd('/'))
                .put("model", profile.model.trim())
                .put("fallbackModels", profile.fallbackModels.take(1000))
                .put("reasoningEffort", profile.reasoningEffort))
        }
        prefs.edit().putString(KEY_PROFILES, array.toString()).apply()
    }

    companion object {
        private const val KEY_PROFILES = "profiles_json"
        private const val KEY_ACTIVE = "active_profile_id"
    }
}
