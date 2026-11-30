package com.cndrih.oreshnik.data
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
class ConversationStore(context: Context) {
    private val prefs = context.getSharedPreferences("conversation_store", Context.MODE_PRIVATE)
    fun load(): List<ChatMessage> = runCatching {
        val a = JSONArray(prefs.getString("messages", "[]"))
        (0 until a.length()).map { val o = a.getJSONObject(it); ChatMessage(o.getString("role"), o.getString("content"), o.optLong("createdAt")) }
    }.getOrDefault(emptyList())
    fun save(items: List<ChatMessage>) {
        val a = JSONArray()
        items.takeLast(100).forEach { a.put(JSONObject().put("role", it.role).put("content", it.content).put("createdAt", it.createdAt)) }
        prefs.edit().putString("messages", a.toString()).apply()
    }
    fun clear() = prefs.edit().remove("messages").apply()
}
