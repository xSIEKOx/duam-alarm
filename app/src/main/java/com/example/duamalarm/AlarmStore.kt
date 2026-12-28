package com.example.duamalarm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object AlarmStore {
    data class Item(val day: Day, val hour: Int, val minute: Int, val label: String)

    private const val PREFS = "alarms"
    private const val KEY = "items"

    fun save(context: Context, items: List<Item>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(JSONObject().apply {
                put("day", item.day.ordinal)
                put("h", item.hour)
                put("m", item.minute)
                put("label", item.label)
            })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    fun load(context: Context): List<Item> {
        val s = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(s)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val day = Day.values().getOrNull(o.getInt("day")) ?: return@mapNotNull null
                Item(day, o.getInt("h"), o.getInt("m"), o.optString("label"))
            }
        } catch (e: Exception) { emptyList() }
    }
}
