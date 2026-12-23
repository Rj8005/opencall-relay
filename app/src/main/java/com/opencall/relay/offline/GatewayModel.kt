package com.opencall.relay.offline

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * B5: the pure gateway model — GW_ANNOUNCE (45) codec, GatewayElection, the daily data budget, tunnel policy and loop guard.
 * No Android; unit-tested. A "gateway" is a phone that opted in to share its internet with the group and has a VALIDATED uplink.
 */
object GatewayModel {
    const val TYPE_GW_ANNOUNCE: Byte = 45
    const val ANNOUNCE_INTERVAL_MS = 3_000L
    /** An announce older than this no longer counts: two intervals (one lost announce is tolerated) + 0.5 s of slack. An
     *  explicit "uplink lost" announce is sent immediately, so only a SILENT failure (phone dies / leaves) takes this long. */
    const val STALE_MS = 6_500L
    /** Worst case from a gateway's last announce to every other phone electing a replacement: the announce goes stale
     *  after [STALE_MS] and the next election step runs at most one [ANNOUNCE_INTERVAL_MS] later. Must stay <= 10 s. */
    const val WORST_CASE_FAILOVER_MS = STALE_MS + ANNOUNCE_INTERVAL_MS
    const val RTT_UNKNOWN = 0xFFFF

    /** [optIn, uplink, metered, charging] in one flags byte, then battery %, then RTT ms (u16, 0xFFFF = unknown). */
    data class Announce(val optIn: Boolean, val uplink: Boolean, val metered: Boolean, val charging: Boolean, val battery: Int, val rttMs: Int)

    fun encode(a: Announce): ByteArray {
        val flags = (if (a.optIn) 1 else 0) or (if (a.uplink) 2 else 0) or (if (a.metered) 4 else 0) or (if (a.charging) 8 else 0)
        return ByteBuffer.allocate(4).put(flags.toByte()).put(a.battery.coerceIn(0, 100).toByte())
            .putShort((if (a.rttMs < 0) RTT_UNKNOWN else a.rttMs.coerceAtMost(0xFFFE)).toShort()).array()
    }

    fun decode(b: ByteArray): Announce? {
        if (b.size < 4) return null
        val f = b[0].toInt() and 0xFF
        val rtt = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        return Announce(f and 1 != 0, f and 2 != 0, f and 4 != 0, f and 8 != 0, (b[1].toInt() and 0xFF).coerceAtMost(100), if (rtt == RTT_UNKNOWN) -1 else rtt)
    }

    class Candidate(val nodeId: Long, val a: Announce)

    fun eligible(a: Announce) = a.optIn && a.uplink

    /** Higher is better: unmetered >> charging >> battery >> RTT. */
    fun score(a: Announce): Long {
        var s = 0L
        if (!a.metered) s += 1_000_000L
        if (a.charging) s += 100_000L
        s += a.battery.coerceIn(0, 100) * 500L                    // up to 50_000
        s += if (a.rttMs < 0) 0L else (1_000L - a.rttMs.coerceAtMost(1_000)).coerceAtLeast(0L)   // up to 1_000
        return s
    }

    /** Ordered best first; ties go to the LOWEST nodeId so every phone computes the same list. */
    fun rank(cands: List<Candidate>): List<Candidate> =
        cands.filter { eligible(it.a) }.sortedWith(compareByDescending<Candidate> { score(it.a) }.thenBy { it.nodeId })

    class Result(val active: Long?, val standby: Long?)

    /** One active + one standby. [previousActive] keeps its seat unless someone is better by more than [STICKY_MARGIN]
     *  (stops two near-equal phones swapping on every announce). */
    fun pick(cands: List<Candidate>, previousActive: Long? = null): Result {
        val ranked = rank(cands)
        if (ranked.isEmpty()) return Result(null, null)
        var active = ranked[0]
        if (previousActive != null) {
            ranked.firstOrNull { it.nodeId == previousActive }?.let { prev ->
                if (score(active.a) - score(prev.a) <= STICKY_MARGIN) active = prev
            }
        }
        val standby = ranked.firstOrNull { it.nodeId != active.nodeId }
        return Result(active.nodeId, standby?.nodeId)
    }
    const val STICKY_MARGIN = 5_000L

    /** Latest announce per phone with a freshness clock. */
    class Tracker {
        private class Entry(val a: Announce, val atMs: Long)
        private val seen = ConcurrentHashMap<Long, Entry>()
        @Volatile var lastActive: Long? = null; private set

        fun update(nodeId: Long, a: Announce, nowMs: Long) { seen[nodeId] = Entry(a, nowMs) }
        fun forget(nodeId: Long) { seen.remove(nodeId) }
        fun clear() { seen.clear(); lastActive = null }

        fun result(nowMs: Long): Result {
            val fresh = seen.entries.filter { nowMs - it.value.atMs <= STALE_MS }.map { Candidate(it.key, it.value.a) }
            return pick(fresh, lastActive).also { lastActive = it.active }
        }
    }

    // ── daily data budget (A5.2) ─────────────────────────────────────────────
    /** Counts bytes this phone relays for others today; refuses new work once [capBytes] (0 = no cap) is reached. */
    class DataBudget(private val capBytes: Long, usedToday: Long = 0L, private var dayKey: Long = -1L) {
        var used: Long = usedToday; private set
        val day: Long get() = dayKey

        private fun roll(dayKeyNow: Long) { if (dayKeyNow != dayKey) { dayKey = dayKeyNow; used = 0L } }

        fun canSpend(bytes: Long, dayKeyNow: Long): Boolean { roll(dayKeyNow); return capBytes <= 0L || used + bytes <= capBytes }

        /** Records [bytes]; false (and nothing recorded) if the cap would be exceeded. */
        fun spend(bytes: Long, dayKeyNow: Long): Boolean {
            roll(dayKeyNow)
            if (capBytes > 0L && used + bytes > capBytes) return false
            used += bytes; return true
        }
    }

    // ── what may cross a gateway ─────────────────────────────────────────────
    /** Video and live audio never cross; neither do per-link/local-only frames. Everything listed is end-to-end signed
     *  (and group-key encrypted), so a gateway cannot forge or read it. */
    private val TUNNEL_TYPES: Set<Int> = setOf(4, 20, 21, 22, 23, 24, 35, 41, 42, 43, 50)
    fun canTunnel(type: Int): Boolean = type in TUNNEL_TYPES
    fun isVideoOrMedia(type: Int): Boolean = type in setOf(1, 2, 3, 37, 38, 39, 40)

    /** The tunnel is one TTL hop. Returns the new ttl, or null when the frame must be dropped. */
    fun tunnelTtl(ttl: Int): Int? = (ttl - 1).takeIf { it > 0 }

    /** Remembers frames already tunneled / injected so nothing ping-pongs between two gateways. Key = the frame's
     *  signature trailer when it has one, else a hash of the whole frame. */
    class LoopGuard(private val ttlMs: Long = 120_000L, private val capacity: Int = 2048) {
        private val map = object : LinkedHashMap<String, Long>(16, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > capacity
        }
        /** True if [key] is new (and records it); false if seen within the TTL. */
        @Synchronized fun firstTime(key: String, nowMs: Long): Boolean {
            val last = map[key]
            if (last != null && nowMs - last <= ttlMs) return false
            map[key] = nowMs; return true
        }
    }
}
