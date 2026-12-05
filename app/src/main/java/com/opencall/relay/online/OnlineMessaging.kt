package com.opencall.relay.online

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.opencall.relay.offline.MessageDedupe
import com.opencall.relay.push.OnlineNotifications
import org.json.JSONObject

/**
 * A3.1-A3.4: online messaging over [OnlineSession]. Sealed per the CONTRACT (see [OnlineMsg]); the recipient's message
 * key is taken from the directory and its signature checked before anything is sealed to it. Incoming: verify, open,
 * dedupe by id, store, `msg_ack`, notify (never with content). Receipts: the server's {type:"receipt", id,
 * state:"delivered"} and client-to-client kind "receipt" for READ.
 */
class OnlineMessaging private constructor(context: Context) {
    private val app = context.applicationContext
    private val session = OnlineSession.get(app)
    private val store = OnlineMessageStore.get(app)
    private val main = Handler(Looper.getMainLooper())
    private val seen = MessageDedupe(ttlMs = 7 * 24 * 3600_000L, capacity = 4096)
    private var notifyPending = 0
    private var notifyScheduled = false

    init {
        session.addMessageListener { type, json -> if (type == "msg" || type == "receipt") Thread { onSignal(type, json) }.start() }
        session.addStateListener { s -> if (s == OnlineSession.State.REGISTERED) Thread { flushOutbox() }.start() }
    }

    /** Result of a send attempt: null on success (queued/sent), else a user-facing reason. */
    fun sendText(to: String, text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return "Empty message"
        return send(to, OnlineMsg.Kind.TEXT, OnlineMsg.textPlain(t), t, 0, null)
    }

    /** [audio] = the recorded AAC/MP4 bytes. */
    fun sendVoice(to: String, audio: ByteArray, durationMs: Int): String? {
        val pt = OnlineMsg.voicePlain(durationMs, audio) ?: return "Voice note too large"
        return send(to, OnlineMsg.Kind.VOICE, pt, null, durationMs, audio)
    }

    private fun send(toRaw: String, kind: OnlineMsg.Kind, plaintext: ByteArray, text: String?, durationMs: Int, audio: ByteArray?): String? {
        val acct = OnlineAccount.get(app) ?: return "Sign in to an online account first"
        val rec = resolve(toRaw) ?: return "Couldn't find that person in the directory"
        val key = rec.msgKeyHex
        if (key == null || !rec.msgKeyVerified) return "Their message key is missing or not verified"
        val built = OnlineMsg.build(acct.key, rec.ocp, kind, plaintext, AccountCrypto.unhex(key))
            ?: return "Message too large"
        val msg = OnlineMessageStore.Msg(built.id, rec.ocp, acct.ocp, System.currentTimeMillis() / 1000, kind, text, durationMs, true,
            OnlineMsg.State.SENDING, true, built.json)
        if (audio != null) store.voiceFile(built.id).writeBytes(audio)
        store.add(msg)
        trySend(msg)
        return null
    }

    private fun resolve(raw: String): DirectoryClient.Record? = when (val t = OcpContacts.parseTarget(raw)) {
        null -> null
        else -> OcpContacts.resolve(t)
    }

    private fun trySend(m: OnlineMessageStore.Msg) {
        val wire = m.wire ?: return
        val fields = LinkedHashMap<String, Any?>()
        JSONObject(wire).let { j -> j.keys().forEach { k -> fields[k] = j.get(k) } }
        if (session.send(fields)) { store.advance(m.id, OnlineMsg.State.SENT); store.dropWire(m.id) }
        else session.wakeFor(20_000L)   // bring the socket up briefly; flushOutbox runs on REGISTERED
    }

    fun flushOutbox() { store.pendingOutgoing().forEach { trySend(it) } }

    // ── incoming ─────────────────────────────────────────────────────────────
    private fun onSignal(type: String, j: JSONObject) {
        when (type) {
            "receipt" -> if (j.optString("state") == "delivered") store.advance(j.optString("id"), OnlineMsg.State.DELIVERED)
            "msg" -> incoming(j)
        }
    }

    private fun incoming(j: JSONObject) {
        val acct = OnlineAccount.get(app) ?: return
        val id = j.optString("id")
        if (id.isNotEmpty() && (store.has(id) || seen.isDuplicate("m|$id"))) { ack(id); return }
        val (opened, rejected) = OnlineMsg.open(j, acct.key, acct.msgKey)
        if (opened == null) {
            Log.w("OnlineMessaging", "dropped message: ${rejected?.reason}")
            if (id.isNotEmpty()) ack(id)       // never leave an undecryptable/forged item in the mailbox forever
            return
        }
        when (opened.kind) {
            OnlineMsg.Kind.TEXT -> store.add(OnlineMessageStore.Msg(opened.id, opened.from, opened.from, opened.ts, opened.kind,
                OnlineMsg.textFrom(opened.plaintext), 0, false, OnlineMsg.State.DELIVERED, false, null)).also { if (it) bump() }
            OnlineMsg.Kind.VOICE -> OnlineMsg.voiceFrom(opened.plaintext)?.let { v ->
                store.voiceFile(opened.id).writeBytes(v.audio)
                if (store.add(OnlineMessageStore.Msg(opened.id, opened.from, opened.from, opened.ts, opened.kind, null, v.durationMs, false,
                        OnlineMsg.State.DELIVERED, false, null))) bump()
            }
            OnlineMsg.Kind.RECEIPT -> OnlineMsg.receiptFrom(opened.plaintext)?.let { (msgId, state) ->
                val m = store.get(msgId)
                if (state == "read" && m != null && m.outgoing && m.thread == opened.from) store.advance(msgId, OnlineMsg.State.READ)
            }
            OnlineMsg.Kind.FILE -> Log.d("OnlineMessaging", "file messages are not supported yet")
        }
        ack(opened.id)
    }

    private fun ack(id: String) { session.send(linkedMapOf("type" to "msg_ack", "id" to id)) }

    /** Coalesces a burst (mailbox drain) into one notification. */
    private fun bump() {
        main.post {
            notifyPending++
            if (!notifyScheduled) {
                notifyScheduled = true
                main.postDelayed({
                    notifyScheduled = false
                    val n = notifyPending; notifyPending = 0
                    if (!OnlineSessionState.foreground) OnlineNotifications.messageArrived(app, n)
                }, 800)
            }
        }
    }

    // ── read receipts (A3.3) ─────────────────────────────────────────────────
    /** Call when a thread is opened: marks its incoming messages read and tells the sender. */
    fun markThreadRead(peer: String) {
        val ids = store.unreadIds(peer)
        if (ids.isEmpty()) return
        ids.forEach { store.markRead(it) }
        Thread({
            val acct = OnlineAccount.get(app) ?: return@Thread
            val rec = DirectoryClient.lookupKey(peer)
            val key = rec?.msgKeyHex
            if (rec == null || key == null || !rec.msgKeyVerified) return@Thread
            ids.forEach { id ->
                OnlineMsg.build(acct.key, peer, OnlineMsg.Kind.RECEIPT, OnlineMsg.receiptPlain(id), AccountCrypto.unhex(key))?.let { b ->
                    session.send(LinkedHashMap(b.fields))
                }
            }
        }, "OnlineReadReceipts").start()
    }

    companion object {
        @Volatile private var instance: OnlineMessaging? = null
        fun get(context: Context): OnlineMessaging =
            instance ?: synchronized(this) { instance ?: OnlineMessaging(context.applicationContext).also { instance = it } }
    }
}

/** Foreground flag for notification decisions (set by the Application's lifecycle callbacks). */
object OnlineSessionState { @Volatile var foreground = false }
