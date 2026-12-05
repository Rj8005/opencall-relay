package com.opencall.relay.offline

import java.security.MessageDigest

/**
 * A1.9: pure duplicate suppression for the three user-visible message types (CHAT 4, PHRASE 35, ATTACHMENT_META 41)
 * across their live AND store-and-forward copies. Keys are kept [ttlMs] (30 min) and the table is bounded.
 *
 * Key = origin nodeId + the message's own id where the payload has one:
 *  - PHRASE: its 5-byte payload `[code][seq u32]` (code+seq is unique per sender);
 *  - ATTACHMENT_META: the 16-byte msgId at the start of the payload;
 *  - CHAT has no id: signed timestamp + SHA-256 of the body (trailer excluded). Origin signs once and sends the SAME
 *    signed bytes live and into the carry queue, so both copies share the timestamp.
 */
class MessageDedupe(private val ttlMs: Long = TTL_MS, private val capacity: Int = CAPACITY) {
    private val lock = Any()
    private val seenAtMs = object : LinkedHashMap<String, Long>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > capacity
    }

    /** True if [key] was already seen within the TTL (a duplicate); otherwise records it and returns false. */
    fun isDuplicate(key: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val it = seenAtMs.entries.iterator()
        while (it.hasNext()) { if (nowMs - it.next().value > ttlMs) it.remove() else break }
        val last = seenAtMs[key]
        if (last != null && nowMs - last <= ttlMs) return true
        seenAtMs[key] = nowMs
        false
    }

    val size: Int get() = synchronized(lock) { seenAtMs.size }

    /** Forget [key] so the same message is processed again (e.g. an upload that could not go out yet). */
    fun forget(key: String) { synchronized(lock) { seenAtMs.remove(key) } }

    companion object {
        const val TTL_MS = 30 * 60 * 1000L
        const val CAPACITY = 1024

        const val TYPE_CHAT: Byte = 4
        const val TYPE_PHRASE: Byte = 35
        const val TYPE_ATTACHMENT_META: Byte = 41

        /** Null for any type this class does not dedupe. [body] is the payload WITHOUT the signature trailer;
         *  [signedTsSec] is the trailer's timestamp (null when unknown — chat then keys on the hash alone). */
        fun keyFor(type: Byte, originId: Long, body: ByteArray, signedTsSec: Long?): String? = when (type) {
            TYPE_CHAT -> "c|${originId}|${signedTsSec ?: -1L}|${sha256Hex(body)}"
            TYPE_PHRASE -> "p|${originId}|${hex(body)}"
            TYPE_ATTACHMENT_META -> if (body.size >= 16) "a|${originId}|${hex(body.copyOf(16))}" else null
            else -> null
        }

        private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
        private fun sha256Hex(b: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(b))
    }
}
