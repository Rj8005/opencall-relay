package com.opencall.relay.offline

/**
 * A19: per-frame-type counters for the receive path, summarised every [intervalMs] (10 s) in ONE log line per window.
 * Everything is logged under the existing "OFFTRACE" tag with the prefix "STATS:", so `grep OFFTRACE` gets the lot.
 *
 * Per type: rx = seen at the socket reader (routeFrame entry), handed = passed to dispatchLocal, drop[reason] = dropped
 * before the handler (verify/aged/decrypt/dup-...). Pure + thread-safe; [now] is injected so tests need no clock.
 */
class MeshStats(private val intervalMs: Long = 10_000L, private val now: () -> Long = System::currentTimeMillis) {
    private class Counts { var rx = 0; var handed = 0; val drops = java.util.TreeMap<String, Int>() }
    private val lock = Any()
    private val byType = java.util.TreeMap<Int, Counts>()
    private var windowStart = now()

    fun rx(type: Byte) = synchronized(lock) { c(type).rx++ }
    fun handed(type: Byte) = synchronized(lock) { c(type).handed++ }
    fun drop(type: Byte, reason: String) = synchronized(lock) { val m = c(type).drops; m[reason] = (m[reason] ?: 0) + 1 }

    private fun c(type: Byte) = byType.getOrPut(type.toInt()) { Counts() }

    /** Returns the summary line and resets the window once [intervalMs] has elapsed since the last one (else null). */
    fun summaryIfDue(): String? = synchronized(lock) {
        val t = now()
        if (t - windowStart < intervalMs) return null
        val line = format(t - windowStart)
        byType.clear(); windowStart = t
        line
    }

    private fun format(elapsedMs: Long): String {
        if (byType.isEmpty()) return "STATS: window=${elapsedMs}ms no frames"
        val parts = byType.entries.joinToString(" ") { (type, c) ->
            val d = if (c.drops.isEmpty()) "" else " drop{" + c.drops.entries.joinToString(",") { "${it.key}=${it.value}" } + "}"
            "t$type[rx=${c.rx} handed=${c.handed}$d]"
        }
        return "STATS: window=${elapsedMs}ms $parts"
    }
}
