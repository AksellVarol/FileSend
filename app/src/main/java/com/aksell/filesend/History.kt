package com.aksell.filesend

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class HistItem(
    val id: String,
    val name: String,
    val size: Long,
    val pageLink: String,
    val deleteLink: String,
    val uploadedAt: Long,
    val expiresAt: Long,
    var status: String // "active" | "deleted"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("size", size)
        .put("pageLink", pageLink)
        .put("deleteLink", deleteLink)
        .put("uploadedAt", uploadedAt)
        .put("expiresAt", expiresAt)
        .put("status", status)

    companion object {
        fun fromJson(o: JSONObject): HistItem = HistItem(
            id = o.optString("id"),
            name = o.optString("name"),
            size = o.optLong("size", -1),
            pageLink = o.optString("pageLink"),
            deleteLink = o.optString("deleteLink"),
            uploadedAt = o.optLong("uploadedAt"),
            expiresAt = o.optLong("expiresAt"),
            status = o.optString("status", "active")
        )

        /** Pure JSON round-trip helpers (unit-testable without Android). */
        fun listToJson(items: List<HistItem>): String {
            val arr = JSONArray()
            items.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listFromJson(text: String): List<HistItem> {
            if (text.isBlank()) return emptyList()
            val arr = JSONArray(text)
            val out = ArrayList<HistItem>(arr.length())
            for (i in 0 until arr.length()) out.add(fromJson(arr.getJSONObject(i)))
            return out
        }
    }
}

/** History persistence in SharedPreferences (JSON). Newest first. */
object HistoryStore {
    private const val PREFS = "filesend"
    private const val KEY = "history_json"
    const val RETENTION_MS = 12L * 60 * 60 * 1000 // دوازده ساعت

    @Synchronized
    fun load(ctx: Context): MutableList<HistItem> {
        val text = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "") ?: ""
        return try {
            HistItem.listFromJson(text).toMutableList()
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun save(ctx: Context, items: List<HistItem>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, HistItem.listToJson(items))
            .apply()
    }

    @Synchronized
    fun add(ctx: Context, item: HistItem) {
        val items = load(ctx)
        items.add(0, item)
        save(ctx, items)
    }

    @Synchronized
    fun find(ctx: Context, id: String): HistItem? = load(ctx).firstOrNull { it.id == id }

    @Synchronized
    fun markDeleted(ctx: Context, id: String) {
        val items = load(ctx)
        items.firstOrNull { it.id == id }?.status = "deleted"
        save(ctx, items)
    }

    /** Active items whose 12 hours are over and still have a delete link. */
    fun overdue(ctx: Context, now: Long = System.currentTimeMillis()): List<HistItem> =
        load(ctx).filter {
            it.status == "active" && it.deleteLink.isNotBlank() && now >= it.expiresAt
        }
}
