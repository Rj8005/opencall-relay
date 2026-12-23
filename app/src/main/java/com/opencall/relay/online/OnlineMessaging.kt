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
        session.addRawListener { type, text, json -> if (type in SIGNALS) Thread { onSignal(type, json, text) }.start() }
        session.addStateListener { s -> if (s == OnlineSession.State.REGISTERED) Thread { flushOutbox(); flushReceipts() }.start() }
    }

    /** Result of a send attempt: null on success (queued/sent), else a user-facing reason. */
    fun sendText(to: String, text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return "Empty message"
        return send(to, OnlineMsg.Kind.TEXT, OnlineMsg.textPlain(t), t, 0, null)
    }

    /** [audio] = the recorded AAC/MP4 bytes. */
    /** Current uplink class (A8.1/A8.2) from the network monitor + the RTT probe. */
    fun thinMode(): ThinPipe.Mode {
        val settings = com.opencall.relay.offline.GatewaySettings.get(app)
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastProbeMs > 30_000L) { lastProbeMs = now; settings.probeRtt() }
        val s = settings.net
        return ThinPipe.mode(s.metered, settings.rttMs, s.bandwidthConstrained, s.satellite)
    }
    private var lastProbeMs = 0L

    fun sendVoice(to: String, audio: ByteArray, durationMs: Int, fmt: Int = OnlineMsg.VOICE_AAC_MP4): String? {
        val m = thinMode()
        if (!ThinPipe.allowsVoice(m)) return "This connection is text-only — voice notes are off"
        if (ThinPipe.voiceMustBeOpusThin(m) && fmt != OnlineMsg.VOICE_OGG_OPUS) return "Slow or metered connection — record the voice note in thin mode"
        if (durationMs > OnlineMsg.MAX_VOICE_MS) return "Voice note too long (max ${OnlineMsg.MAX_VOICE_MS / 1000} s)"
        val pt = OnlineMsg.voicePlain(durationMs, audio, fmt) ?: return TOO_LARGE
        return send(to, OnlineMsg.Kind.VOICE, pt, null, durationMs, audio)
    }

    private fun send(toRaw: String, kind: OnlineMsg.Kind, plaintext: ByteArray, text: String?, durationMs: Int, audio: ByteArray?): String? {
        val acct = OnlineAccount.get(app) ?: return "Sign in to an online account first"
        val rec = when (val l = resolve(toRaw)) {
            null, DirectoryClient.Lookup.NotFound -> return "Couldn't find that person in the directory"
            DirectoryClient.Lookup.Unreachable -> return DIRECTORY_UNREACHABLE
            is DirectoryClient.Lookup.Found -> l.record
        }
        val key = rec.msgKeyHex
        if (key == null || !rec.msgKeyVerified) return "Their message key is missing or not verified"
        val tsMs = System.currentTimeMillis()
        val built = OnlineMsg.build(acct.key, rec.ocp, kind, plaintext, AccountCrypto.unhex(key), tsMs = tsMs)
            ?: return TOO_LARGE
        val msg = OnlineMessageStore.Msg(built.id, rec.ocp, acct.ocp, tsMs / 1000, kind, text, durationMs, true,
            OnlineMsg.State.SENDING, true, built.json)
        bridgeBlock(built.json.toByteArray(Charsets.UTF_8).size,
            session.state == OnlineSession.State.REGISTERED, com.opencall.relay.offline.OfflineMediaTransport.meshActive())?.let { return it }
        if (audio != null) store.voiceFile(built.id).writeBytes(audio)
        store.add(msg)
        trySend(msg)
        return null
    }

    private fun resolve(raw: String): DirectoryClient.Lookup? = OcpContacts.parseTarget(raw)?.let { OcpContacts.resolveLookup(it) }

    private fun trySend(m: OnlineMessageStore.Msg) {
        val wire = m.wire ?: return
        val fields = LinkedHashMap<String, Any?>()
        JSONObject(wire).let { j -> j.keys().forEach { k -> fields[k] = j.get(k) } }
        // S8: "sent" means the SERVER accepted it (msg_sent / msg_queued, see onSignal) — writing to the socket is not enough, so the
        // envelope is kept until then and resent on the next connect (the server answers a repeat with msg_dup).
        if (session.send(fields)) return
        else {
            // B5: no uplink here. A mesh gateway (or any phone that later gets one) can upload the envelope, unchanged.
            com.opencall.relay.offline.OfflineMediaTransport.sendBridgedMsgActive(wire)   // stays "sending" until our own socket (or the server receipt) confirms
            session.wakeFor(20_000L)   // and bring our own socket up briefly; flushOutbox runs on REGISTERED
        }
    }

    /** A8.1: on a thin pipe every text goes before any voice note. */
    fun flushOutbox() {
        ThinPipe.order(store.pendingOutgoing(), thinMode(), { it.kind == OnlineMsg.Kind.TEXT }, { it.tsSec }).forEach { trySend(it) }
    }

    // ── incoming ─────────────────────────────────────────────────────────────
    private fun onSignal(type: String, j: JSONObject, raw: String) {
        when (type) {
            "receipt" -> if (j.optString("state") == "delivered") store.advance(j.optString("id"), OnlineMsg.State.DELIVERED)
            "msg_sent", "msg_queued", "msg_dup" -> { store.advance(j.optString("id"), OnlineMsg.State.SENT); store.dropWire(j.optString("id")) }
            "msg_error" -> if (j.optString("reason") in PERMANENT_ERRORS) { store.advance(j.optString("id"), OnlineMsg.State.FAILED); store.dropWire(j.optString("id")) }
            "msg" -> incoming(j, raw)
        }
    }

    private fun incoming(j: JSONObject, raw: String, doAck: Boolean = true) {
        val acct = OnlineAccount.get(app) ?: return
        val to = j.optString("to")
        if (to != acct.ocp && !to.startsWith("grp:")) {
            // B5: not for this account. The active gateway vouches for mesh members: hand the envelope on UNCHANGED (never re-signed).
            if (doAck && com.opencall.relay.offline.OfflineMediaTransport.deliverOnlineToMeshActive(raw, to)) ack(j.optString("id"))
            return
        }
        val id = j.optString("id")
        if (id.isNotEmpty() && (store.has(id) || seen.isDuplicate("m|$id"))) { if (doAck) ack(id); return }
        val (opened, rejected) = OnlineMsg.open(j, acct.key, acct.msgKey)
        if (opened == null) {
            Log.w("OnlineMessaging", "dropped message: ${rejected?.reason}")
            if (id.isNotEmpty() && doAck) ack(id)       // never leave an undecryptable/forged item in the mailbox forever
            return
        }
        when (opened.kind) {
            OnlineMsg.Kind.TEXT -> store.add(OnlineMessageStore.Msg(opened.id, opened.from, opened.from, OnlineMsg.tsToSec(opened.ts), opened.kind,
                OnlineMsg.textFrom(opened.plaintext), 0, false, OnlineMsg.State.DELIVERED, false, null)).also { if (it) bump() }
            OnlineMsg.Kind.VOICE -> OnlineMsg.voiceFrom(opened.plaintext)?.let { v ->
                store.voiceFile(opened.id).writeBytes(v.audio)
                // text carries the declared mime, so the thread can say "can't play" for a type the player does not handle
                if (store.add(OnlineMessageStore.Msg(opened.id, opened.from, opened.from, OnlineMsg.tsToSec(opened.ts), opened.kind, v.mime, v.durationMs, false,
                        OnlineMsg.State.DELIVERED, false, null))) bump()
            }
            OnlineMsg.Kind.RECEIPT -> OnlineMsg.receiptFrom(opened.plaintext)?.let { (msgId, state) ->
                val m = store.get(msgId)
                if (state == "read" && m != null && m.outgoing && m.thread == opened.from) store.advance(msgId, OnlineMsg.State.READ)
            }
            OnlineMsg.Kind.FILE -> OnlineMsg.fileFrom(opened.plaintext)?.let { f ->
                store.attachmentFile(opened.id).writeBytes(f.data)
                if (store.add(OnlineMessageStore.Msg(opened.id, opened.from, opened.from, OnlineMsg.tsToSec(opened.ts), opened.kind,
                        "📎 ${f.name} (${f.data.size / 1024 + 1} KB)", 0, false, OnlineMsg.State.DELIVERED, false, null))) bump()
            } ?: Log.w("OnlineMessaging", "dropped a file message: bad size/hash")
        }
        if (doAck) ack(opened.id)
    }

    private fun ack(id: String) { session.send(linkedMapOf("type" to "msg_ack", "id" to id)) }

    /** B5: an envelope that reached this phone through the mesh (BRIDGED_MSG) — verified and opened exactly like an online one. */
    fun processBridged(j: JSONObject) { Thread { incoming(j, j.toString(), doAck = false) }.start() }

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

    // ── read receipts (S8) ───────────────────────────────────────────────────
    /** Call when a thread is opened (any thread, old ones too): marks its incoming messages read and sends a receipt for every
     *  message that has none yet. A receipt that cannot be sent now (directory or socket down) is retried on the next open
     *  and on the next connect — it is never dropped. */
    fun markThreadRead(peer: String) {
        store.unreadIds(peer).forEach { store.markRead(it) }
        if (store.unreceipted(peer).isEmpty()) return
        Thread({ sendReceipts(peer) }, "OnlineReadReceipts").start()
    }

    /** Sends every outstanding read receipt of every thread (called when the socket registers). */
    fun flushReceipts() { store.unreceipted().map { it.thread }.distinct().forEach { sendReceipts(it) } }

    @Synchronized private fun sendReceipts(peer: String) {
        val pending = store.unreceipted(peer)
        if (pending.isEmpty()) return
        val acct = OnlineAccount.get(app) ?: return
        val rec = (DirectoryClient.keyLookup(peer) as? DirectoryClient.Lookup.Found)?.record
        val key = rec?.msgKeyHex
        if (rec == null || key == null || !rec.msgKeyVerified) { Log.d("OnlineMessaging", "read receipts waiting: no verified key for the peer right now"); return }
        // A17: ONE receipt per thread, for the newest message only; the older ones are covered by it and marked done too.
        val newest = receiptTarget(pending) ?: return
        val b = OnlineMsg.build(acct.key, peer, OnlineMsg.Kind.RECEIPT, OnlineMsg.receiptPlain(newest.id), AccountCrypto.unhex(key)) ?: return
        if (!session.send(LinkedHashMap(b.fields))) return            // socket down: retried on the next connect
        store.markReceiptSent(pending.map { it.id })
    }

    companion object {
        /** A17: the single message a thread's read receipt refers to (newest). */
        fun receiptTarget(pending: List<OnlineMessageStore.Msg>): OnlineMessageStore.Msg? = pending.maxByOrNull { it.tsSec }
        const val DIRECTORY_UNREACHABLE = "Directory unreachable, message not sent"
        const val TOO_LARGE = "Message too large (max 256 KB)"
        const val TOO_LARGE_FOR_GATEWAY = "Too large to send through the gateway, max 64 KB"
        /** A16: without a direct uplink a mesh phone can only send via BRIDGED_MSG, which carries at most
         *  [com.opencall.relay.offline.GatewayWire.MAX_BRIDGED_BYTES]. Null = ok; direct sends keep the 256 KB limit. */
        fun bridgeBlock(envelopeBytes: Int, directUplink: Boolean, meshActive: Boolean): String? =
            if (!directUplink && meshActive && envelopeBytes > com.opencall.relay.offline.GatewayWire.MAX_BRIDGED_BYTES) TOO_LARGE_FOR_GATEWAY else null
        private val SIGNALS = setOf("msg", "receipt", "msg_sent", "msg_queued", "msg_dup", "msg_error")
        /** server msg_error reasons that a retry cannot fix (offline_unavailable can, so it stays queued). */
        private val PERMANENT_ERRORS = setOf("bad_id", "bad_from", "bad_to", "bad_ts", "bad_kind", "bad_ct", "bad_sig", "too_large", "from_mismatch", "groups_unsupported")
        @Volatile private var instance: OnlineMessaging? = null
        fun get(context: Context): OnlineMessaging =
            instance ?: synchronized(this) { instance ?: OnlineMessaging(context.applicationContext).also { instance = it } }
    }
}

/** Foreground flag for notification decisions (set by the Application's lifecycle callbacks). */
object OnlineSessionState { @Volatile var foreground = false }
