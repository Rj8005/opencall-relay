package com.opencall.relay.offline

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * A20: chat wire + store, independent of any Activity.
 *
 * Why new frame types: TYPE_CHAT (4) carries bare text — no id — so the only possible dedupe was (sender, signed-second,
 * sha256(body)), which both drops two identical texts sent in the same second and cannot acknowledge a specific message.
 * TYPE_CHAT_MSG (51) = [msgId 16][utf8 text], TYPE_CHAT_ACK (52) = [msgId 16] sent by the receiver to the origin.
 * TYPE_CHAT (4) is still received (old peers, optical envelope) exactly as before.
 */
object ChatWire {
    const val TYPE_CHAT_MSG: Byte = 51
    const val TYPE_CHAT_ACK: Byte = 52
    const val ID_LEN = 16

    private val rnd = SecureRandom()
    fun newId(): ByteArray = ByteArray(ID_LEN).also { rnd.nextBytes(it) }
    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun encodeMsg(id: ByteArray, text: String): ByteArray { require(id.size == ID_LEN); return id + text.toByteArray(Charsets.UTF_8) }
    /** (msgIdHex, text) or null if too short. */
    fun decodeMsg(p: ByteArray): Pair<String, String>? =
        if (p.size < ID_LEN) null else hex(p.copyOf(ID_LEN)) to String(p, ID_LEN, p.size - ID_LEN, Charsets.UTF_8)
    fun encodeAck(id: ByteArray): ByteArray { require(id.size == ID_LEN); return id.copyOf() }
    fun decodeAck(p: ByteArray): String? = if (p.size != ID_LEN) null else hex(p)
}

/** Backoff for unacknowledged chat: 2 s, 4 s, 8 s ... capped at 60 s, until acked or [EXPIRY_MS] (24 h). */
object ChatResend {
    const val EXPIRY_MS = 24L * 60 * 60 * 1000
    fun delayMs(attempt: Int): Long = minOf(60_000L, 2_000L shl attempt.coerceIn(0, 10))
}

/**
 * The chat store, owned by the process (not the UI). Receives the moment the transport hands a frame over, persists to
 * [file] (JSON, atomic), dedupes ONLY by msgId, keeps unread counts, and notifies listeners. Panels only observe.
 * [thread] = peer nodeId for a 1:1 chat, [MeshFrame.BROADCAST_ID] for the group thread.
 */
class MeshChatRepository(private val file: File?, private val nowMs: () -> Long = System::currentTimeMillis) {

    enum class State { SENDING, DELIVERED, EXPIRED, RECEIVED }

    data class Record(
        val msgId: String, val thread: Long, val fromNode: Long, val fromName: String, val text: String,
        val tsMs: Long, val outgoing: Boolean, val state: State, val read: Boolean,
        val ackedBy: Set<Long> = emptySet(), val attempts: Int = 0, val nextResendAtMs: Long = 0L, val seq: Long = 0L
    )

    sealed class Event {
        data class Incoming(val record: Record) : Event()
        data class DeliveryChanged(val record: Record) : Event()
        data class ThreadRead(val thread: Long) : Event()
    }

    private val lock = Any()
    private val byId = LinkedHashMap<String, Record>()
    private var seqCounter = 0L
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Event) -> Unit>()

    init { load() }

    fun addListener(l: (Event) -> Unit) { listeners.add(l) }
    fun removeListener(l: (Event) -> Unit) { listeners.remove(l) }

    /** Returns true if [msgId] is new (stored); false for a duplicate. Same-text/same-second messages are NOT duplicates. */
    fun receive(msgId: String, thread: Long, fromNode: Long, fromName: String, text: String, tsMs: Long = nowMs()): Boolean {
        val rec: Record
        synchronized(lock) {
            if (byId.containsKey(msgId)) return false
            rec = Record(msgId, thread, fromNode, fromName, text, tsMs, false, State.RECEIVED, false, seq = ++seqCounter)
            byId[msgId] = rec
            trim(); save()
        }
        listeners.forEach { it(Event.Incoming(rec)) }
        return true
    }

    fun addOutgoing(msgId: String, thread: Long, localNode: Long, text: String, tsMs: Long = nowMs()): Record {
        val rec: Record
        synchronized(lock) {
            rec = Record(msgId, thread, localNode, "", text, tsMs, true, State.SENDING, true,
                nextResendAtMs = tsMs + ChatResend.delayMs(0), seq = ++seqCounter)
            byId[msgId] = rec
            trim(); save()
        }
        return rec
    }

    /** An ack from [fromNode] for [msgId]. A 1:1 message is delivered by its peer's ack; a group message by the first ack
     *  (the sender then keeps resending only to the peers that have not acked yet). Idempotent. */
    fun markAcked(msgId: String, fromNode: Long): Boolean {
        val rec: Record
        synchronized(lock) {
            val cur = byId[msgId] ?: return false
            if (!cur.outgoing || fromNode in cur.ackedBy) return false
            rec = cur.copy(ackedBy = cur.ackedBy + fromNode, state = State.DELIVERED)
            byId[msgId] = rec; save()
        }
        listeners.forEach { it(Event.DeliveryChanged(rec)) }
        return true
    }

    /** A message to resend now to the [targets] that have not acked. Callers resend, then call [noteResent]. */
    data class Resend(val record: Record, val targets: Set<Long>)

    /** [recipients] gives the nodes a thread's message is owed to (group: the current roster; 1:1: the peer). */
    fun dueResends(recipients: (thread: Long) -> Set<Long>, now: Long = nowMs()): List<Resend> = synchronized(lock) {
        val out = ArrayList<Resend>()
        for (r in byId.values.toList()) {
            if (!r.outgoing || r.state == State.EXPIRED) continue
            if (now - r.tsMs > ChatResend.EXPIRY_MS) { byId[r.msgId] = r.copy(state = if (r.ackedBy.isEmpty()) State.EXPIRED else r.state); continue }
            if (now < r.nextResendAtMs) continue
            val owed = recipients(r.thread) - r.ackedBy
            if (owed.isNotEmpty()) out.add(Resend(r, owed))
        }
        out
    }

    fun noteResent(msgId: String, now: Long = nowMs()) = synchronized(lock) {
        val r = byId[msgId] ?: return@synchronized
        byId[msgId] = r.copy(attempts = r.attempts + 1, nextResendAtMs = now + ChatResend.delayMs(r.attempts + 1))
        save()
    }

    /** A peer just connected: messages it has not acked become due immediately. */
    fun dueForNewPeer(peer: Long): List<Record> = synchronized(lock) {
        byId.values.filter { it.outgoing && it.state != State.EXPIRED && peer !in it.ackedBy && (it.thread == MeshFrame.BROADCAST_ID || it.thread == peer) }
    }

    /** True while any sent message may still need a resend (so the tick keeps itself scheduled). */
    fun hasOutstanding(now: Long = nowMs()): Boolean = synchronized(lock) {
        byId.values.any { it.outgoing && it.state != State.EXPIRED && now - it.tsMs <= ChatResend.EXPIRY_MS && it.state == State.SENDING } ||
            byId.values.any { it.outgoing && it.state == State.DELIVERED && now - it.tsMs <= 120_000L && it.thread == MeshFrame.BROADCAST_ID }
    }

    fun messages(thread: Long): List<Record> = synchronized(lock) { byId.values.filter { it.thread == thread }.sortedWith(compareBy({ it.tsMs }, { it.seq })) }
    fun get(msgId: String): Record? = synchronized(lock) { byId[msgId] }
    fun size(): Int = synchronized(lock) { byId.size }
    fun unread(thread: Long): Int = synchronized(lock) { byId.values.count { it.thread == thread && !it.outgoing && !it.read } }
    fun unreadTotal(): Int = synchronized(lock) { byId.values.count { !it.outgoing && !it.read } }

    fun markThreadRead(thread: Long) {
        synchronized(lock) {
            var changed = false
            for (r in byId.values.toList()) if (r.thread == thread && !r.outgoing && !r.read) { byId[r.msgId] = r.copy(read = true); changed = true }
            if (changed) save()
            if (!changed) return
        }
        listeners.forEach { it(Event.ThreadRead(thread)) }
    }

    private fun trim() { while (byId.size > MAX) byId.remove(byId.keys.first()) }

    private fun save() {
        val f = file ?: return
        try {
            val a = JSONArray()
            byId.values.forEach { r ->
                a.put(JSONObject().put("id", r.msgId).put("th", r.thread).put("from", r.fromNode).put("name", r.fromName)
                    .put("text", r.text).put("ts", r.tsMs).put("out", r.outgoing).put("st", r.state.name).put("read", r.read)
                    .put("acked", JSONArray(r.ackedBy.toList())).put("att", r.attempts).put("next", r.nextResendAtMs).put("seq", r.seq))
            }
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(a.toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (_: Exception) { /* a failed write must never lose the in-memory message */ }
    }

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        try {
            val a = JSONArray(f.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val acked = o.optJSONArray("acked")?.let { j -> (0 until j.length()).map { j.getLong(it) }.toSet() } ?: emptySet()
                val r = Record(o.getString("id"), o.getLong("th"), o.getLong("from"), o.optString("name"), o.getString("text"), o.getLong("ts"),
                    o.getBoolean("out"), State.valueOf(o.getString("st")), o.getBoolean("read"), acked, o.optInt("att"), o.optLong("next"), o.optLong("seq"))
                byId[r.msgId] = r
                if (r.seq > seqCounter) seqCounter = r.seq
            }
        } catch (_: Exception) { byId.clear() }
    }

    companion object {
        const val MAX = 2000
        @Volatile private var instance: MeshChatRepository? = null
        /** Process-wide instance, persisted under filesDir/mesh_chat/chat.json. */
        fun get(context: android.content.Context): MeshChatRepository =
            instance ?: synchronized(this) {
                instance ?: MeshChatRepository(File(context.applicationContext.filesDir, "mesh_chat/chat.json")).also { instance = it }
            }
        /** True while a chat panel is on screen — the notifier stays quiet then. */
        @Volatile var uiVisible = false
        /** A28: the thread whose panel is open RIGHT NOW (null = no panel, or the Activity is not resumed). */
        @Volatile var openThread: Long? = null
    }
}
