package com.opencall.relay.offline

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** A5.6: this phone's twin links (admin-side). Holds the REMOTE group's id/key learned from the in-person offer exchange. */
class TwinStore private constructor(context: Context) {
    class Entry(val linkId: String, val myGroup: String, val remoteGroup: String, val remoteEpoch: Int, val remoteKey: ByteArray,
                val remoteAdminPub: ByteArray, val complete: Boolean)

    private val prefs = context.applicationContext.getSharedPreferences("opencall", Context.MODE_PRIVATE)
    private val lock = Any()

    fun all(): List<Entry> = synchronized(lock) {
        try {
            val a = JSONArray(prefs.getString(KEY, "[]"))
            (0 until a.length()).map { val o = a.getJSONObject(it)
                Entry(o.getString("l"), o.getString("mg"), o.getString("rg"), o.getInt("re"), Base64.getDecoder().decode(o.getString("rk")),
                    Base64.getDecoder().decode(o.getString("rp")), o.getBoolean("c")) }
        } catch (_: Exception) { emptyList() }
    }

    fun get(linkId: String): Entry? = all().firstOrNull { it.linkId == linkId }
    fun completeLinkIds(): List<String> = all().filter { it.complete }.map { it.linkId }

    fun put(e: Entry) = synchronized(lock) {
        val list = all().filter { it.linkId != e.linkId } + e
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("l", it.linkId).put("mg", it.myGroup).put("rg", it.remoteGroup).put("re", it.remoteEpoch)
            .put("rk", Base64.getEncoder().encodeToString(it.remoteKey)).put("rp", Base64.getEncoder().encodeToString(it.remoteAdminPub)).put("c", it.complete)) }
        prefs.edit().putString(KEY, a.toString()).apply()
    }

    fun remove(linkId: String) = synchronized(lock) {
        val a = JSONArray(); all().filter { it.linkId != linkId }.forEach { it2 ->
            a.put(JSONObject().put("l", it2.linkId).put("mg", it2.myGroup).put("rg", it2.remoteGroup).put("re", it2.remoteEpoch)
                .put("rk", Base64.getEncoder().encodeToString(it2.remoteKey)).put("rp", Base64.getEncoder().encodeToString(it2.remoteAdminPub)).put("c", it2.complete)) }
        prefs.edit().putString(KEY, a.toString()).apply()
    }

    companion object {
        private const val KEY = "twin_links_v1"
        @Volatile private var instance: TwinStore? = null
        fun get(context: Context): TwinStore = instance ?: synchronized(this) { instance ?: TwinStore(context.applicationContext).also { instance = it } }
    }
}
