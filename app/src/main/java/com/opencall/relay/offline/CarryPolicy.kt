package com.opencall.relay.offline

/** Admission and eviction rules for the store-and-forward queue. Pure; unit-tested. */
object CarryPolicy {
    enum class SigCheck { VALID, INVALID, UNKNOWN_SENDER }

    class Meta(
        val msgId: String, val originId: Long, val isSos: Boolean, val createdUnix: Long,
        val expiryMins: Int, val hopCount: Int, val size: Int, val unverified: Boolean
    )

    const val MAX_ENTRIES = 200
    const val MAX_BYTES = 1_500_000
    const val DEFAULT_EXPIRY_MINS = 24 * 60
    const val UNKNOWN_PER_SENDER = 20
    const val UNKNOWN_TOTAL = 100
    const val UNKNOWN_MAX_AGE_MINS = 10
    const val SOS_MAX_ENTRIES = 20
    const val SOS_MAX_BYTES = 256 * 1024
    const val SOS_MAX_AGE_MINS = 24 * 60

    fun lifetimeSec(m: Meta): Long {
        var mins = if (m.expiryMins > 0) m.expiryMins else DEFAULT_EXPIRY_MINS
        if (m.isSos) mins = minOf(mins, SOS_MAX_AGE_MINS)
        if (m.unverified) mins = minOf(mins, UNKNOWN_MAX_AGE_MINS)
        return mins * 60L
    }

    fun expired(m: Meta, nowSec: Long): Boolean = nowSec - m.createdUnix > lifetimeSec(m)

    /** msgIds to drop so every cap holds. Unverified entries go before verified ones, this phone's own go last. */
    fun overCapacity(entries: List<Meta>, localNodeId: Long): Set<String> {
        val order = compareBy<Meta>({ it.originId == localNodeId }, { !it.unverified }, { it.createdUnix })
        val drop = LinkedHashSet<String>()
        fun trim(group: List<Meta>, maxCount: Int, maxBytes: Int) {
            var count = group.size
            var bytes = group.sumOf { it.size }
            for (m in group.sortedWith(order)) {
                if (count <= maxCount && bytes <= maxBytes) return
                drop.add(m.msgId); count--; bytes -= m.size
            }
        }
        fun live() = entries.filter { it.msgId !in drop }
        live().filter { it.unverified }.groupBy { it.originId }.values.forEach { trim(it, UNKNOWN_PER_SENDER, Int.MAX_VALUE) }
        trim(live().filter { it.unverified }, UNKNOWN_TOTAL, Int.MAX_VALUE)
        trim(live().filter { it.isSos }, SOS_MAX_ENTRIES, SOS_MAX_BYTES)
        trim(live().filter { !it.isSos }, MAX_ENTRIES, MAX_BYTES)
        return drop
    }
}
