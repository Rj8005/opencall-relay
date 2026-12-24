package com.opencall.relay.offline

import org.json.JSONObject
import java.io.File

/**
 * A27: the SOS episode ids this phone has already raised an alert for, persisted so a process restart (or a carried replay hours
 * later) never turns "the same SOS" into a second alert. Entries expire after [ttlMs] (the 6 h carry window) and the table is bounded.
 */
class SosSeenStore(private val file: File?, private val ttlMs: Long = 6L * 60 * 60 * 1000, private val capacity: Int = 128) {
    private val lock = Any()
    private val seen = LinkedHashMap<String, Long>()

    init { load() }

    /** True exactly once per id within the TTL (the FIRST sight); records it. */
    fun firstSight(id: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val it = seen.entries.iterator()
        while (it.hasNext()) if (nowMs - it.next().value > ttlMs) it.remove()
        if (seen.containsKey(id)) { seen[id] = nowMs; return false }
        seen[id] = nowMs
        while (seen.size > capacity) seen.remove(seen.keys.first())
        save()
        true
    }

    fun contains(id: String): Boolean = synchronized(lock) { seen.containsKey(id) }

    private fun save() {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(JSONObject(seen as Map<*, *>).toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (_: Exception) { }
    }

    private fun load() {
        val f = file ?: return
        try { val o = JSONObject(f.readText()); o.keys().forEach { k -> seen[k] = o.getLong(k) } } catch (_: Exception) { }
    }
}
