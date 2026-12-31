package io.github.cool0707.leafedit

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Most-recently-used file list, stored as a small JSON array in SharedPreferences. */
class Recents(private val sp: SharedPreferences) {
    class Item(
        @JvmField val uri: String,
        @JvmField val name: String,
        @JvmField val time: Long,
        /** Folder (tree URI) the user picked to look up this document's pictures in, if any. */
        @JvmField val imageBase: String? = null,
    )

    private var cache: ArrayList<Item>? = null

    fun list(): List<Item> {
        cache?.let { return it }
        val out = ArrayList<Item>()
        try {
            val arr = JSONArray(sp.getString(KEY, "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Item(o.getString("u"), o.optString("n"), o.optLong("t"), o.optString("b").ifEmpty { null }))
            }
        } catch (_: Exception) {
        }
        cache = out
        return out
    }

    /** Adds or moves to the top. Returns the entries pushed off the end of the list. */
    fun add(uri: String, name: String, now: Long): List<Item> {
        val l = ArrayList(list())
        val base = l.firstOrNull { it.uri == uri }?.imageBase
        l.removeAll { it.uri == uri }
        l.add(0, Item(uri, name, now, base))
        val dropped = ArrayList<Item>()
        while (l.size > MAX) dropped.add(l.removeAt(l.size - 1))
        store(l)
        return dropped
    }

    fun remove(uri: String) {
        val l = ArrayList(list())
        if (l.removeAll { it.uri == uri }) store(l)
    }

    fun contains(uri: String): Boolean = list().any { it.uri == uri }

    fun imageBase(uri: String): String? = list().firstOrNull { it.uri == uri }?.imageBase

    fun setImageBase(uri: String, base: String) {
        val l = ArrayList(list())
        val i = l.indexOfFirst { it.uri == uri }
        if (i < 0) return
        l[i] = Item(uri, l[i].name, l[i].time, base)
        store(l)
    }

    private fun store(l: ArrayList<Item>) {
        cache = l
        val arr = JSONArray()
        for (it in l) {
            val o = JSONObject().put("u", it.uri).put("n", it.name).put("t", it.time)
            if (it.imageBase != null) o.put("b", it.imageBase)
            arr.put(o)
        }
        sp.edit().putString(KEY, arr.toString()).apply()
    }

    private companion object {
        const val KEY = "recents"
        const val MAX = 30
    }
}
