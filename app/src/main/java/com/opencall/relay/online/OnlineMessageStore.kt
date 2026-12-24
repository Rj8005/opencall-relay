package com.opencall.relay.online

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A3.1: on-device store for ONLINE message threads (one JSON file, capped). Voice audio lives in files beside it.
 * Thread key = the peer's ocp address. Never holds anything the server could not already not-read: it is local only.
 */
class OnlineMessageStore private constructor(context: Context) {
    data class Msg(
        val id: String, val thread: String, val from: String, val tsSec: Long, val kind: OnlineMsg.Kind,
        val text: String?, val durationMs: Int, val outgoing: Boolean, val state: OnlineMsg.State,
        val read: Boolean, val wire: String?,
        /** Incoming only: the read receipt for this message has been handed to the server. */
        val rcptSent: Boolean = false
    )
    data class Thread(val peer: String, val last: Msg, val unread: Int)

    private val dir = File(context.applicationContext.filesDir, "online_msgs").apply { mkdirs() }
    private val file = File(dir, "messages.json")
    private val lock = Any()
    private val items = ArrayList<Msg>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    init { load() }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    fun has(id: String): Boolean = synchronized(lock) { items.any { it.id == id } }
    fun get(id: String): Msg? = synchronized(lock) { items.firstOrNull { it.id == id } }

    fun add(m: Msg): Boolean {
        synchronized(lock) {
            if (items.any { it.id == m.id }) return false
            items.add(m)
            while (items.size > MAX) { val old = items.removeAt(0); voiceFile(old.id).delete() }
            save()
        }
        listeners.forEach { it() }
        return true
    }

    fun advance(id: String, to: OnlineMsg.State) = update(id) { it.copy(state = OnlineMsg.advance(it.state, to)) }
    /** A18: a "read" receipt for [refId] marks that message and every earlier one I sent in [thread] as READ (never a downgrade). */
    fun markReadThrough(thread: String, refId: String) {
        val ids = synchronized(lock) { idsReadThrough(items, thread, refId) }
        ids.forEach { advance(it, OnlineMsg.State.READ) }
    }
    fun markRead(id: String) = update(id) { it.copy(read = true) }
    fun dropWire(id: String) = update(id) { it.copy(wire = null) }

    private fun update(id: String, f: (Msg) -> Msg) {
        var changed = false
        synchronized(lock) {
            val i = items.indexOfFirst { it.id == id }
            if (i >= 0) { val n = f(items[i]); if (n != items[i]) { items[i] = n; changed = true; save() } }
        }
        if (changed) listeners.forEach { it() }
    }

    fun messages(peer: String): List<Msg> = synchronized(lock) { items.filter { it.thread == peer }.sortedBy { it.tsSec } }

    fun threads(): List<Thread> = synchronized(lock) {
        items.groupBy { it.thread }.map { (peer, ms) -> Thread(peer, ms.maxByOrNull { it.tsSec }!!, ms.count { !it.outgoing && !it.read }) }
            .sortedByDescending { it.last.tsSec }
    }

    fun unreadTotal(): Int = synchronized(lock) { items.count { !it.outgoing && !it.read } }
    fun unreadIds(peer: String): List<String> = synchronized(lock) { items.filter { it.thread == peer && !it.outgoing && !it.read }.map { it.id } }

    /** Outgoing messages still waiting for the socket (SENDING with a stored envelope). */
    fun pendingOutgoing(): List<Msg> = synchronized(lock) { items.filter { it.outgoing && it.state == OnlineMsg.State.SENDING && it.wire != null } }

    fun voiceFile(id: String) = File(dir, "$id.m4a")
    fun attachmentFile(id: String) = File(dir, "$id.bin")

    /** Incoming messages whose read receipt has not been sent yet (oldest first), newest [max] only. */
    fun unreceipted(peer: String? = null, max: Int = Int.MAX_VALUE): List<Msg> = synchronized(lock) {
        items.filter { !it.outgoing && it.read && !it.rcptSent && (peer == null || it.thread == peer) }.sortedBy { it.tsSec }.takeLast(max)
    }
    fun markReceiptSent(ids: Collection<String>) = ids.forEach { id -> update(id) { it.copy(rcptSent = true) } }

    fun clearAll() {
        synchronized(lock) { items.clear(); dir.listFiles()?.forEach { it.delete() } }
        listeners.forEach { it() }
    }

    private fun save() {
        val a = JSONArray()
        items.forEach { m ->
            a.put(JSONObject().put("id", m.id).put("thread", m.thread).put("from", m.from).put("ts", m.tsSec).put("kind", m.kind.wire)
                .put("text", m.text ?: JSONObject.NULL).put("dur", m.durationMs).put("out", m.outgoing).put("state", m.state.name)
                .put("read", m.read).put("wire", m.wire ?: JSONObject.NULL).put("rcpt", m.rcptSent))
        }
        val tmp = File(dir, "messages.json.tmp")
        tmp.writeText(a.toString())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val a = JSONArray(file.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                items.add(Msg(o.getString("id"), o.getString("thread"), o.getString("from"), o.getLong("ts"),
                    OnlineMsg.Kind.of(o.getString("kind")) ?: continue, if (o.isNull("text")) null else o.getString("text"),
                    o.optInt("dur"), o.getBoolean("out"), OnlineMsg.State.valueOf(o.getString("state")), o.getBoolean("read"),
                    if (o.isNull("wire")) null else o.getString("wire"), o.optBoolean("rcpt", false)))
            }
        } catch (_: Exception) { items.clear() }
    }

    companion object {
        private const val MAX = 500
        /** Outgoing messages in [thread] up to and including [refId] (by time, ties by insertion order). Empty if [refId] is not mine/in the thread. */
        fun idsReadThrough(items: List<Msg>, thread: String, refId: String): List<String> {
            val refIdx = items.indexOfFirst { it.id == refId && it.outgoing && it.thread == thread }
            if (refIdx < 0) return emptyList()
            val ref = items[refIdx]
            return items.withIndex().filter { (i, x) ->
                x.outgoing && x.thread == thread && (x.tsSec < ref.tsSec || (x.tsSec == ref.tsSec && i <= refIdx))
            }.map { it.value.id }
        }
        @Volatile private var instance: OnlineMessageStore? = null
        fun get(context: Context): OnlineMessageStore =
            instance ?: synchronized(this) { instance ?: OnlineMessageStore(context.applicationContext).also { instance = it } }
    }
}
