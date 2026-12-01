package com.opencall.relay.offline

import java.util.concurrent.ConcurrentHashMap

/**
 * A1.3: pure "at most once per [intervalMs] per key" gate, used so a peer spamming bad carried frames can't flood
 * the log (one line per origin per minute). The map is bounded: stale keys are pruned once it grows past [maxKeys].
 */
class PerKeyThrottle(private val intervalMs: Long, private val maxKeys: Int = 256) {
    private val lastAtMs = ConcurrentHashMap<Long, Long>()

    /** True (and records [nowMs]) if [key] has not fired within the last [intervalMs]. */
    fun shouldFire(key: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = lastAtMs[key]
        if (last != null && nowMs - last < intervalMs) return false
        lastAtMs[key] = nowMs
        if (lastAtMs.size > maxKeys) lastAtMs.entries.removeIf { nowMs - it.value >= intervalMs }
        return true
    }
}
