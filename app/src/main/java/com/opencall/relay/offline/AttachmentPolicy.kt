package com.opencall.relay.offline

/** Who may deliver or fetch an attachment body, and which bodies to discard. Pure; unit-tested. */
object AttachmentPolicy {
    const val QUOTA_BYTES = 200L * 1024 * 1024
    const val MAX_AGE_MS = 7L * 24 * 3600 * 1000

    class Stored(val msgId: String, val bytes: Long, val modifiedMs: Long)

    /** Data is taken only for a request we made, from the peer we asked. */
    fun acceptData(requestedFrom: Long?, srcId: Long): Boolean = requestedFrom == srcId

    fun mayServe(recipients: Set<Long>, requesterId: Long): Boolean = requesterId in recipients

    /** Everything older than 7 days, then oldest first until the total fits the quota. */
    fun toDelete(stored: List<Stored>, nowMs: Long): Set<String> {
        val drop = stored.filter { nowMs - it.modifiedMs > MAX_AGE_MS }.map { it.msgId }.toMutableSet()
        var total = stored.filter { it.msgId !in drop }.sumOf { it.bytes }
        for (s in stored.filter { it.msgId !in drop }.sortedBy { it.modifiedMs }) {
            if (total <= QUOTA_BYTES) break
            drop.add(s.msgId); total -= s.bytes
        }
        return drop
    }
}
