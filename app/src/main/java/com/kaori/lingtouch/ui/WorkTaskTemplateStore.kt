package com.kaori.lingtouch.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedWorkTemplate(val name: String, val prompt: String)

/** Small private store for reusable Work-mode prompt templates. */
class WorkTaskTemplateStore(context: Context) {
    private val preferences = context.getSharedPreferences("work_task_templates", Context.MODE_PRIVATE)

    fun all(): List<SavedWorkTemplate> = runCatching {
        val items = JSONArray(preferences.getString("items", "[]"))
        buildList {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val name = item.optString("name").trim()
                val prompt = item.optString("prompt").trim()
                if (name.isNotBlank() && prompt.isNotBlank()) add(SavedWorkTemplate(name, prompt))
            }
        }
    }.getOrDefault(emptyList())

    fun save(name: String, prompt: String) {
        val normalizedName = name.trim().take(60)
        val normalizedPrompt = prompt.trim().take(12_000)
        require(normalizedName.isNotBlank() && normalizedPrompt.isNotBlank()) { "模板名称和内容不能为空" }
        val templates = all().filterNot { it.name.equals(normalizedName, ignoreCase = true) }
            .take(99) + SavedWorkTemplate(normalizedName, normalizedPrompt)
        val items = JSONArray()
        templates.forEach { items.put(JSONObject().put("name", it.name).put("prompt", it.prompt)) }
        preferences.edit().putString("items", items.toString()).apply()
    }
}
