package com.opencall.relay.offline

/**
 * Frames waiting for their sender's public key. Anyone connected can invent sender ids, so the bounds are global:
 * entry count and bytes (oldest dropped first) and an age limit, plus a per-key count. Pure; unit-tested.
 */
class PendingQueue<T>(
    private val maxEntries: Int = 64,
    private val maxBytes: Long = 2L * 1024 * 1024,
    private val ttlMs: Long = 60_000L,
    private val maxPerKey: Int = 32
) {
    private class Entry<T>(val key: String, val item: T, val bytes: Int, val atMs: Long)

    private val entries = ArrayDeque<Entry<T>>()
    private var bytes = 0L

    @Synchronized fun add(key: String, item: T, size: Int, nowMs: Long) {
        expire(nowMs)
        if (size > maxBytes) return
        if (entries.count { it.key == key } >= maxPerKey) removeAt(entries.indexOfFirst { it.key == key })
        entries.addLast(Entry(key, item, size, nowMs))
        bytes += size
        while (entries.size > maxEntries || bytes > maxBytes) removeAt(0)
    }

    /** Removes and returns the unexpired items for [key], oldest first. */
    @Synchronized fun drain(key: String, nowMs: Long): List<T> {
        expire(nowMs)
        val out = entries.filter { it.key == key }
        out.forEach { entries.remove(it); bytes -= it.bytes }
        return out.map { it.item }
    }

    @Synchronized fun size(): Int = entries.size
    @Synchronized fun totalBytes(): Long = bytes

    private fun removeAt(i: Int) { bytes -= entries.removeAt(i).bytes }
    private fun expire(nowMs: Long) { while (entries.isNotEmpty() && nowMs - entries.first().atMs > ttlMs) removeAt(0) }
}
