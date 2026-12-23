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
    const val MAX_VOICE_BYTES = 140 * 1024            // raw audio: base64 in the inner JSON, then base64 again in ct (x16/9) must fit 256 KB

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

    // ── plaintext codecs (S7: UTF-8 JSON, always "v":1) ─────────────────────
    const val MAX_VOICE_MS = 60_000                   // S7: voice <= 60 s

    private fun json(vararg f: Pair<String, Any?>): ByteArray =
        JsonOut.stringify(linkedMapOf<String, Any?>("v" to 1).also { m -> f.forEach { m[it.first] = it.second } }).toByteArray(Charsets.UTF_8)

    private fun parse(pt: ByteArray): JSONObject? = try {
        JSONObject(String(pt, Charsets.UTF_8)).takeIf { it.optInt("v", 0) == 1 }
    } catch (_: Exception) { null }

    /** text {v:1, t}. */
    fun textPlain(text: String): ByteArray = json("t" to text)
    /** The text of a text message; a pre-S7 peer's raw UTF-8 text is still shown as is. */
    fun textFrom(pt: ByteArray): String = parse(pt)?.takeIf { it.has("t") }?.getString("t") ?: String(pt, Charsets.UTF_8)

    const val VOICE_AAC_MP4 = 1      // AAC-LC in MP4 (audio/mp4) — normal voice notes
    const val VOICE_OGG_OPUS = 2     // Opus 8 kbps in Ogg (audio/ogg; codecs=opus) — thin-pipe voice notes (A8.1)
    const val MIME_AAC_MP4 = "audio/mp4"
    const val MIME_OGG_OPUS = "audio/ogg;codecs=opus"

    fun mimeFor(fmt: Int) = if (fmt == VOICE_OGG_OPUS) MIME_OGG_OPUS else MIME_AAC_MP4

    /** True for the audio types the player handles: AAC/MP4 and Opus in Ogg or WebM (a bare audio/ogg or audio/webm is Opus too). */
    fun isPlayableAudioMime(mime: String): Boolean {
        val m = mime.trim().lowercase()
        val base = m.substringBefore(';').trim()
        val codecs = m.substringAfter("codecs=", "").trim('"', ' ')
        return when (base) {
            "audio/ogg", "audio/webm" -> codecs.isEmpty() || codecs.contains("opus")
            "audio/opus", "audio/mp4", "audio/m4a", "audio/aac", "audio/mpeg" -> true
            else -> false
        }
    }

    /** voice {v:1, mime, dur (ms), d (base64)}; null when empty, over [MAX_VOICE_BYTES] or over [MAX_VOICE_MS]. */
    fun voicePlain(durationMs: Int, audio: ByteArray, fmt: Int = VOICE_AAC_MP4): ByteArray? {
        if (audio.isEmpty() || audio.size > MAX_VOICE_BYTES || durationMs > MAX_VOICE_MS) return null
        return json("mime" to mimeFor(fmt), "dur" to durationMs, "d" to Base64.getEncoder().encodeToString(audio))
    }

    class Voice(val durationMs: Int, val audio: ByteArray, val mime: String = MIME_AAC_MP4) {
        val fmt: Int get() = if (mime.lowercase().contains("opus")) VOICE_OGG_OPUS else VOICE_AAC_MP4
    }
    fun voiceFrom(pt: ByteArray): Voice? {
        parse(pt)?.let { j ->
            if (!j.has("d")) return null
            val audio = try { Base64.getDecoder().decode(j.getString("d")) } catch (_: Exception) { return null }
            val mime = j.optString("mime", "").ifEmpty { return null }
            if (audio.isEmpty() || !mime.lowercase().startsWith("audio/")) return null
            return Voice(j.optInt("dur", 0), audio, mime)
        }
        // pre-S7 peer: 0x01|0x02 || durationMs u32 BE || audio
        if (pt.size < 6 || pt[0].toInt() !in 1..2) return null
        val b = java.nio.ByteBuffer.wrap(pt); val fmt = b.get().toInt()
        val dur = b.int
        return Voice(dur, ByteArray(b.remaining()).also { b.get(it) }, mimeFor(fmt))
    }

    /** file {v:1, name, mime, size, sha256 (hex), d (base64)}. */
    fun filePlain(name: String, mime: String, data: ByteArray): ByteArray? {
        if (data.isEmpty() || data.size > MAX_MESSAGE_BYTES) return null
        return json("name" to name, "mime" to mime, "size" to data.size, "sha256" to AccountCrypto.sha256Hex(data),
            "d" to Base64.getEncoder().encodeToString(data))
    }

    class FileMsg(val name: String, val mime: String, val data: ByteArray)
    /** Null unless size and sha256 both match the data. */
    fun fileFrom(pt: ByteArray): FileMsg? {
        val j = parse(pt) ?: return null
        val data = try { Base64.getDecoder().decode(j.getString("d")) } catch (_: Exception) { return null }
        if (j.optInt("size", -1) != data.size || !j.optString("sha256").equals(AccountCrypto.sha256Hex(data), ignoreCase = true)) return null
        return FileMsg(j.optString("name").ifEmpty { "file" }, j.optString("mime", "application/octet-stream"), data)
    }

    /** receipt {v:1, ref:<msgId>, state:"read"}. */
    fun receiptPlain(ref: String, state: String = "read"): ByteArray = json("ref" to ref, "state" to state)
    /** (ref, state); a pre-S7 peer's {"id","state"} is accepted too. */
    fun receiptFrom(pt: ByteArray): Pair<String, String>? = try {
        val j = JSONObject(String(pt, Charsets.UTF_8))
        val ref = j.optString("ref").ifEmpty { j.optString("id") }
        if (ref.isEmpty()) null else ref to j.getString("state")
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
