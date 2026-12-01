package com.opencall.relay.offline

/**
 * A1.2: pure (no android.*) replay cache plus the one admission rule every verify path shares.
 *
 * The rule is **pubkey lookup -> verify -> record seen**. A signature only enters the cache after it has verified,
 * so (a) a frame queued because its pubkey is unknown is not recorded and can succeed when retried, and (b) a
 * forged frame can never take one of the [capacity] slots (or evict a real entry).
 */
class SeenSignatureCache(private val capacity: Int) {
    private val lock = Any()
    private val map = object : LinkedHashMap<String, Long>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > capacity
    }

    /** Read-only: never inserts. */
    fun contains(key: String): Boolean = synchronized(lock) { map.containsKey(key) }

    /** True if [key] was newly recorded, false if it was already present. */
    fun recordIfAbsent(key: String): Boolean = synchronized(lock) {
        if (map.containsKey(key)) false else { map[key] = System.currentTimeMillis(); true }
    }

    val size: Int get() = synchronized(lock) { map.size }

    enum class Admit { ACCEPTED, REPLAY, UNKNOWN_PUBKEY, BAD_SIGNATURE }

    companion object {
        /**
         * [verify] is only called when a pubkey is known and [key] has not been seen. [key] is recorded only when
         * [verify] returns true.
         */
        fun admit(cache: SeenSignatureCache, key: String, hasPubkey: Boolean, verify: () -> Boolean): Admit {
            if (cache.contains(key)) return Admit.REPLAY
            if (!hasPubkey) return Admit.UNKNOWN_PUBKEY
            if (!verify()) return Admit.BAD_SIGNATURE
            // Lost a race with a concurrent identical frame: the first one wins, this one is a replay.
            if (!cache.recordIfAbsent(key)) return Admit.REPLAY
            return Admit.ACCEPTED
        }
    }
}
