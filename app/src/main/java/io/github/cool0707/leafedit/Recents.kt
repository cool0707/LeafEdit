package io.github.cool0707.leafedit

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Most-recently-used file list, stored as a small JSON array in SharedPreferences. */
class Recents(private val sp: SharedPreferences) {
    class Item(@JvmField val uri: String, @JvmField val name: String, @JvmField val time: Long)

    private var cache: ArrayList<Item>? = null

    fun list(): List<Item> {
        cache?.let { return it }
        val out = ArrayList<Item>()
        try {
            val arr = JSONArray(sp.getString(KEY, "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Item(o.getString("u"), o.optString("n"), o.optLong("t")))
            }
        } catch (_: Exception) {
        }
        cache = out
        return out
    }

    /** Adds or moves to the top. Returns the entries pushed off the end of the list. */
    fun add(uri: String, name: String, now: Long): List<Item> {
        val l = ArrayList(list())
        l.removeAll { it.uri == uri }
        l.add(0, Item(uri, name, now))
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

    private fun store(l: ArrayList<Item>) {
        cache = l
        val arr = JSONArray()
        for (it in l) arr.put(JSONObject().put("u", it.uri).put("n", it.name).put("t", it.time))
        sp.edit().putString(KEY, arr.toString()).apply()
    }

    private companion object {
        const val KEY = "recents"
        const val MAX = 30
    }
}
