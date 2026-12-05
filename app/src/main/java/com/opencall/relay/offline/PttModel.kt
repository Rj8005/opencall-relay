package com.opencall.relay.offline

import java.nio.ByteBuffer

/**
 * B6: live push-to-talk — the pure parts (all unit-tested): PTT_CTRL (48) / PTT_AUDIO (49) / server-frame codecs, the floor
 * (one speaker per channel, 30 s per turn) and the ~200 ms jitter buffer. The channel is the group (its id = the admin's nodeId).
 */
object PttModel {
    const val TYPE_PTT_CTRL: Byte = 48
    const val TYPE_PTT_AUDIO: Byte = 49
    const val MAX_TURN_MS = 30_000L
    const val FRAME_MS = 20
    const val OPUS_BITRATE = 16_000
    const val JITTER_FRAMES = 10                 // ~200 ms
    const val SERVER_AUDIO_MARKER: Byte = 0x50

    enum class Op(val wire: Int, val server: String) {
        REQ(1, "req"), GRANT(2, "grant"), DENY(3, "deny"), RELEASE(4, "release");
        companion object {
            fun of(w: Int) = values().firstOrNull { it.wire == w }
            fun ofServer(s: String?) = values().firstOrNull { it.server == s }
        }
    }

    /** PTT_CTRL payload: [channel 8][op u8][holder 8][seq u16] = 19 bytes. `holder` = nodeId of the speaker (0 for none). */
    class Ctrl(val channel: Long, val op: Op, val holder: Long, val seq: Int)

    fun encodeCtrl(c: Ctrl): ByteArray = ByteBuffer.allocate(19).putLong(c.channel).put(c.op.wire.toByte()).putLong(c.holder).putShort(c.seq.toShort()).array()

    fun decodeCtrl(b: ByteArray): Ctrl? {
        if (b.size != 19) return null
        val buf = ByteBuffer.wrap(b)
        val ch = buf.long; val op = Op.of(buf.get().toInt() and 0xFF) ?: return null
        return Ctrl(ch, op, buf.long, buf.short.toInt() and 0xFFFF)
    }

    /** PTT_AUDIO payload: [seq u16][Opus 20 ms]. The speaker is the frame's srcId. */
    fun encodeAudio(seq: Int, opus: ByteArray): ByteArray = ByteBuffer.allocate(2 + opus.size).putShort(seq.toShort()).put(opus).array()
    class Audio(val seq: Int, val opus: ByteArray)
    fun decodeAudio(b: ByteArray): Audio? =
        if (b.size < 3 || b.size > 2 + 1275) null else Audio(((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF), b.copyOfRange(2, b.size))

    /** Server audio on the signal WebSocket: binary [0x50][channel 8][seq 2][Opus 20 ms]. */
    fun encodeServerAudio(channel: Long, seq: Int, opus: ByteArray): ByteArray =
        ByteBuffer.allocate(1 + 8 + 2 + opus.size).put(SERVER_AUDIO_MARKER).putLong(channel).putShort(seq.toShort()).put(opus).array()
    class ServerAudio(val channel: Long, val seq: Int, val opus: ByteArray)
    fun decodeServerAudio(b: ByteArray): ServerAudio? {
        if (b.size < 12 || b[0] != SERVER_AUDIO_MARKER) return null
        val buf = ByteBuffer.wrap(b); buf.get()
        val ch = buf.long; val seq = buf.short.toInt() and 0xFFFF
        return ServerAudio(ch, seq, ByteArray(buf.remaining()).also { buf.get(it) })
    }

    // ── floor ────────────────────────────────────────────────────────────────
    /** One speaker per channel; a turn lasts at most [MAX_TURN_MS]. The group owner runs this locally; when the group is
     *  bridged the SERVER's decision wins ([applyServer]). Pure: time is passed in. */
    class Floor(val channel: Long) {
        var holder: Long = 0L; private set
        var seq: Int = 0; private set
        private var startedMs = 0L
        val busy: Boolean get() = holder != 0L

        class Decision(val op: Op, val holder: Long, val seq: Int)

        /** [nodeId] asks to talk. Granted if the floor is free, expired, or already theirs (refresh). */
        fun request(nodeId: Long, nowMs: Long): Decision {
            expire(nowMs)
            if (holder == 0L || holder == nodeId) {
                if (holder != nodeId) { holder = nodeId; startedMs = nowMs; seq = (seq + 1) and 0xFFFF }
                return Decision(Op.GRANT, holder, seq)
            }
            return Decision(Op.DENY, holder, seq)
        }

        /** Only the holder can release. Returns the RELEASE decision to broadcast, or null if [nodeId] did not hold the floor. */
        fun release(nodeId: Long): Decision? {
            if (holder != nodeId || holder == 0L) return null
            val d = Decision(Op.RELEASE, holder, seq); holder = 0L; return d
        }

        /** Call every second: ends a turn that ran over 30 s. */
        fun tick(nowMs: Long): Decision? {
            if (holder != 0L && nowMs - startedMs >= MAX_TURN_MS) { val d = Decision(Op.RELEASE, holder, seq); holder = 0L; return d }
            return null
        }

        private fun expire(nowMs: Long) { tick(nowMs) }

        /** The server arbitrates a bridged group: its grant/release replaces our local state. */
        fun applyServer(op: Op, holderNodeId: Long, nowMs: Long) {
            when (op) {
                Op.GRANT -> { if (holder != holderNodeId) { seq = (seq + 1) and 0xFFFF }; holder = holderNodeId; startedMs = nowMs }
                Op.RELEASE -> holder = 0L
                else -> Unit
            }
        }

        /** A listener's view: whose audio to play. */
        fun mayPlay(srcId: Long): Boolean = holder != 0L && holder == srcId
    }

    // ── jitter buffer ────────────────────────────────────────────────────────
    /** Reorders by 16-bit sequence number and holds [JITTER_FRAMES] (~200 ms) before the first frame is released; frames
     *  that arrive after their slot was played are dropped. */
    class Jitter(private val target: Int = JITTER_FRAMES, private val maxHeld: Int = 50) {
        private val held = java.util.TreeMap<Int, ByteArray>()   // keyed by unwrapped sequence number
        private var nextSeq = -1
        private var started = false
        private var lastRaw = -1

        /** 16-bit wraparound-safe unwrap relative to the last frame we saw. */
        private fun unwrap(raw: Int): Int {
            if (lastRaw < 0) { lastRaw = raw; return raw }
            val delta = ((raw - (lastRaw and 0xFFFF) + 0x18000) and 0xFFFF) - 0x8000
            val full = lastRaw + delta
            if (delta > 0) lastRaw = full
            return full
        }

        /** Adds a frame. False if it was dropped (late or duplicate). */
        fun push(rawSeq: Int, opus: ByteArray): Boolean {
            val s = unwrap(rawSeq and 0xFFFF)
            if (nextSeq >= 0 && s < nextSeq) return false
            if (held.containsKey(s)) return false
            held[s] = opus
            while (held.size > maxHeld) held.pollFirstEntry()
            return true
        }

        /** The next frame to play at a 20 ms tick, or null (still filling / a gap). A missing frame is skipped once the buffer is full again. */
        fun poll(): ByteArray? {
            if (!started) {
                if (held.size < target) return null
                started = true; nextSeq = held.firstKey()
            }
            val exact = held.remove(nextSeq)
            if (exact != null) { nextSeq++; return exact }
            // gap: wait for it unless we are already holding a full buffer behind it — then skip it (packet loss)
            if (held.size >= target) { nextSeq++; return null }
            return null
        }

        val size: Int get() = held.size
        fun reset() { held.clear(); nextSeq = -1; started = false; lastRaw = -1 }
    }
}
