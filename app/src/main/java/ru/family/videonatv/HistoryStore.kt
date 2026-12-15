package ru.family.videonatv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object HistoryStore {
    data class Item(val id: String, val title: String)

    private const val PREFS = "tvcast"
    private const val KEY_RECENT = "history_recent"
    private const val KEY_FAV = "history_favorites"

    private fun load(ctx: Context, key: String): List<Item> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(key, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<Item>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                val title = o.optString("title", "")
                if (id.isNotBlank()) out.add(Item(id, title))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun save(ctx: Context, key: String, items: List<Item>) {
        val arr = JSONArray()
        for (it in items) arr.put(JSONObject().put("id", it.id).put("title", it.title))
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }

    fun loadRecent(ctx: Context): List<Item> = load(ctx, KEY_RECENT)
    fun loadFavorites(ctx: Context): List<Item> = load(ctx, KEY_FAV)

    fun addRecent(ctx: Context, id: String, title: String) {
        if (id.isBlank()) return
        val list = loadRecent(ctx).filter { it.id != id }.toMutableList()
        list.add(0, Item(id, title.ifBlank { "Видео" }))
        save(ctx, KEY_RECENT, list.take(15))
    }

    fun isFavorite(ctx: Context, id: String): Boolean =
        loadFavorites(ctx).any { it.id == id }

    fun toggleFavorite(ctx: Context, id: String, title: String): Boolean {
        if (id.isBlank()) return false
        val list = loadFavorites(ctx).toMutableList()
        val existing = list.indexOfFirst { it.id == id }
        return if (existing >= 0) {
            list.removeAt(existing)
            save(ctx, KEY_FAV, list)
            false
        } else {
            list.add(0, Item(id, title.ifBlank { "Видео" }))
            save(ctx, KEY_FAV, list.take(30))
            true
        }
    }
}
