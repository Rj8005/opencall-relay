package com.opencall.relay.online

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64

/**
 * A3.1: the online "msg" envelope of the CONTRACT, pure and unit-tested.
 *   {type:"msg", id:<32-hex random>, from:<ocp>, to:<ocp>|"grp:<groupId>", ts, kind:"text"|"voice"|"file"|"receipt",
 *    ct:<base64>, sig}
 *  ct  = sealed box (S5: ephemeral X25519 + recipient msgKey -> HKDF-SHA256(empty salt, "ocp-msg-v1") -> AES-256-GCM with
 *        AAD "ocp-msg-v1|<id>|<from>|<to>|<kind>"), see [AccountCrypto.seal]
 *  sig = account key over "msg|<id>|<from>|<to>|<ts>|<kind>|<sha256hex(raw ct bytes)>"  (S6)
 * `ts` is unix MILLISECONDS (S1; the server rejects ts < 1e11). Plaintext by kind: text = UTF-8; voice = 0x01 || durationMs u32 BE || audio/mp4 (AAC-LC) bytes;
 * receipt = UTF-8 JSON {"id":"<msgId>","state":"read"}.
 */
object OnlineMsg {
    const val MAX_MESSAGE_BYTES = 256 * 1024          // mailbox limit per message (the whole envelope)
    const val MAX_VOICE_BYTES = 150 * 1024            // raw audio, leaves room for sealing + base64
    const val VOICE_MIME = "audio/mp4"

    enum class Kind(val wire: String) { TEXT("text"), VOICE("voice"), FILE("file"), RECEIPT("receipt");
        companion object { fun of(s: String?) = values().firstOrNull { it.wire == s } } }

    class Built(val id: String, val json: String, val fields: LinkedHashMap<String, Any?>)
    class Opened(val id: String, val from: String, val to: String, val ts: Long, val kind: Kind, val plaintext: ByteArray)

    sealed class Rejected(val reason: String) {
        object Malformed : Rejected("malformed")
        object BadSignature : Rejected("bad_signature")
        object NotForMe : Rejected("not_for_me")
        object CannotDecrypt : Rejected("cannot_decrypt")
        object TooLarge : Rejected("too_large")
    }

    /** Seconds for the local store/UI. A peer that still sends seconds (< 1e11) is shown correctly too. */
    fun tsToSec(ts: Long): Long = if (ts >= 100_000_000_000L) ts / 1000 else ts

    fun newId(random: SecureRandom = SecureRandom()): String = ByteArray(16).also { random.nextBytes(it) }.let(AccountCrypto::hex)

    /** Builds a signed envelope. [recipientMsgKey] must already be a VERIFIED directory key. */
    fun build(me: AccountCrypto.AccountKey, to: String, kind: Kind, plaintext: ByteArray, recipientMsgKey: ByteArray,
              tsMs: Long = System.currentTimeMillis(), id: String = newId(), random: SecureRandom = SecureRandom(),
              ephSeed: ByteArray? = null, nonce: ByteArray? = null): Built? {
        val ct = AccountCrypto.seal(plaintext, recipientMsgKey, AccountCrypto.msgAad(id, me.ocp, to, kind.wire), random, ephSeed, nonce)
        val ct64 = Base64.getEncoder().encodeToString(ct)
        val sig = me.signB64(AccountCrypto.msgSigText(id, me.ocp, to, tsMs, kind.wire, ct))
        val fields = linkedMapOf<String, Any?>("type" to "msg", "id" to id, "from" to me.ocp, "to" to to, "ts" to tsMs,
            "kind" to kind.wire, "ct" to ct64, "sig" to sig)
        val json = JsonOut.stringify(fields)
        if (json.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) return null
        return Built(id, json, fields)
    }

    /** Verifies the sender's signature (the sender address IS the Ed25519 key) and opens the box with MY message key. */
    fun open(j: JSONObject, me: AccountCrypto.AccountKey, myMsgKey: AccountCrypto.MsgKey): Pair<Opened?, Rejected?> {
        val id = j.optString("id"); val from = j.optString("from"); val to = j.optString("to")
        val kind = Kind.of(j.optString("kind")); val ct64 = j.optString("ct"); val sig = j.optString("sig")
        if (!Regex("^[0-9a-f]{32}$").matches(id) || kind == null || ct64.isEmpty() || sig.isEmpty() || !j.has("ts")) return null to Rejected.Malformed
        val pub = AccountCrypto.ocpToPub(from) ?: return null to Rejected.Malformed
        if (to != me.ocp && !to.startsWith("grp:")) return null to Rejected.NotForMe
        val ct = try { Base64.getDecoder().decode(ct64) } catch (_: Exception) { return null to Rejected.Malformed }
        val ts = j.optLong("ts")
        val ok = try { AccountCrypto.verifyEd25519(pub, AccountCrypto.msgSigText(id, from, to, ts, kind.wire, ct), AccountCrypto.unb64(sig)) } catch (_: Exception) { false }
        if (!ok) return null to Rejected.BadSignature
        val pt = try { AccountCrypto.open(ct, myMsgKey, AccountCrypto.msgAad(id, from, to, kind.wire)) } catch (_: Exception) { return null to Rejected.CannotDecrypt }
        return Opened(id, from, to, ts, kind, pt) to null
    }

    // ── plaintext codecs ─────────────────────────────────────────────────────
    fun textPlain(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)
    fun textFrom(pt: ByteArray): String = String(pt, Charsets.UTF_8)

    const val VOICE_AAC_MP4 = 1      // AAC-LC in MP4 (audio/mp4) — normal voice notes
    const val VOICE_OGG_OPUS = 2     // Opus 8 kbps in Ogg (audio/ogg; codecs=opus) — thin-pipe voice notes (A8.1)

    fun voicePlain(durationMs: Int, audio: ByteArray, fmt: Int = VOICE_AAC_MP4): ByteArray? {
        if (audio.isEmpty() || audio.size > MAX_VOICE_BYTES) return null
        return java.nio.ByteBuffer.allocate(5 + audio.size).put(fmt.toByte()).putInt(durationMs).put(audio).array()
    }

    class Voice(val durationMs: Int, val audio: ByteArray, val fmt: Int = VOICE_AAC_MP4)
    fun voiceFrom(pt: ByteArray): Voice? {
        if (pt.size < 6 || pt[0].toInt() !in 1..2) return null
        val b = java.nio.ByteBuffer.wrap(pt); b.get()
        val dur = b.int
        return Voice(dur, ByteArray(b.remaining()).also { b.get(it) }, pt[0].toInt())
    }

    fun receiptPlain(msgId: String, state: String = "read"): ByteArray = JSONObject().put("id", msgId).put("state", state).toString().toByteArray()
    fun receiptFrom(pt: ByteArray): Pair<String, String>? = try {
        val j = JSONObject(String(pt)); j.getString("id") to j.getString("state")
    } catch (_: Exception) { null }

    // ── delivery state (ticks) ───────────────────────────────────────────────
    enum class State { SENDING, SENT, DELIVERED, READ, FAILED }

    /** A state only moves forward (a late "delivered" never downgrades "read"); FAILED only from SENDING. */
    fun advance(current: State, incoming: State): State = when {
        incoming == State.FAILED -> if (current == State.SENDING) State.FAILED else current
        current == State.FAILED -> current
        incoming.ordinal > current.ordinal -> incoming
        else -> current
    }

    /** 1 tick = sent to the server, 2 = delivered, 2 coloured = read. */
    fun ticks(s: State): String = when (s) { State.SENDING -> "…"; State.SENT -> "✓"; State.DELIVERED -> "✓✓"; State.READ -> "✓✓ read"; State.FAILED -> "✕" }
}
