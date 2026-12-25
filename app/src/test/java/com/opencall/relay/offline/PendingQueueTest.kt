package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Test

class PendingQueueTest {
    @Test fun globalEntryCapDropsOldestAcrossKeys() {
        val q = PendingQueue<Int>(maxEntries = 64)
        repeat(100) { q.add("k$it", it, 10, 0) }
        assertEquals(64, q.size())
        assertEquals(emptyList<Int>(), q.drain("k0", 0))
        assertEquals(listOf(99), q.drain("k99", 0))
    }

    @Test fun byteCap() {
        val q = PendingQueue<Int>()
        repeat(20) { q.add("k$it", it, 256 * 1024, 0) }
        assertEquals(8, q.size())
        assertEquals(2L * 1024 * 1024, q.totalBytes())
        q.add("big", 1, 3 * 1024 * 1024, 0)
        assertEquals(8, q.size())
    }

    @Test fun expiresAfterSixtySeconds() {
        val q = PendingQueue<Int>()
        q.add("a", 1, 1, 0)
        q.add("a", 2, 1, 30_000)
        assertEquals(listOf(2), q.drain("a", 60_001))
        assertEquals(0L, q.totalBytes())
    }

    @Test fun perKeyCapKeepsNewest() {
        val q = PendingQueue<Int>(maxPerKey = 2)
        repeat(4) { q.add("a", it, 1, 0) }
        assertEquals(listOf(2, 3), q.drain("a", 0))
    }
}
