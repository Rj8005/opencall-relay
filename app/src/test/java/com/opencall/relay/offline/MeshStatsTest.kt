package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MeshStatsTest {
    @Test fun `counts per type and drop reason, one line per 10 s window, then resets`() {
        var t = 0L
        val s = MeshStats(10_000L) { t }
        repeat(4) { s.rx(4) }
        repeat(3) { s.handed(4) }
        s.drop(4, "dup-msgid")
        s.rx(20); s.handed(20)
        assertNull(s.summaryIfDue())
        t = 10_000
        assertEquals("STATS: window=10000ms t4[rx=4 handed=3 drop{dup-msgid=1}] t20[rx=1 handed=1]", s.summaryIfDue())
        t = 15_000
        assertNull(s.summaryIfDue())
        t = 20_000
        assertEquals("STATS: window=10000ms no frames", s.summaryIfDue())
    }
}
