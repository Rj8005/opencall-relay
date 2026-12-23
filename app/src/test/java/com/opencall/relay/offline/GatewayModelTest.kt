package com.opencall.relay.offline

import com.opencall.relay.offline.GatewayModel.Announce
import com.opencall.relay.offline.GatewayModel.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayModelTest {
    private fun a(optIn: Boolean = true, uplink: Boolean = true, metered: Boolean = false, charging: Boolean = false, battery: Int = 50, rtt: Int = 100) =
        Announce(optIn, uplink, metered, charging, battery, rtt)

    @Test fun `announce codec round trips`() {
        val x = a(metered = true, charging = true, battery = 87, rtt = 321)
        assertEquals(x, GatewayModel.decode(GatewayModel.encode(x)))
        assertEquals(-1, GatewayModel.decode(GatewayModel.encode(a(rtt = -1)))!!.rttMs)
        assertEquals(4, GatewayModel.encode(x).size)
        assertNull(GatewayModel.decode(ByteArray(3)))
    }

    @Test fun `only opted-in phones with an uplink are eligible`() {
        assertFalse(GatewayModel.eligible(a(optIn = false))); assertFalse(GatewayModel.eligible(a(uplink = false))); assertTrue(GatewayModel.eligible(a()))
        assertNull(GatewayModel.pick(listOf(Candidate(1, a(optIn = false)), Candidate(2, a(uplink = false)))).active)
    }

    @Test fun `unmetered beats metered, then charging, battery and RTT`() {
        assertEquals(2L, GatewayModel.pick(listOf(Candidate(1, a(metered = true, charging = true, battery = 100)), Candidate(2, a(metered = false, battery = 5)))).active)
        assertEquals(2L, GatewayModel.pick(listOf(Candidate(1, a(battery = 90)), Candidate(2, a(charging = true, battery = 40)))).active)
        assertEquals(1L, GatewayModel.pick(listOf(Candidate(1, a(battery = 80)), Candidate(2, a(battery = 60)))).active)
        assertEquals(2L, GatewayModel.pick(listOf(Candidate(1, a(rtt = 600)), Candidate(2, a(rtt = 40)))).active)
    }

    @Test fun `one active and one standby, ties go to the lowest nodeId`() {
        val r = GatewayModel.pick(listOf(Candidate(9, a()), Candidate(3, a()), Candidate(5, a())))
        assertEquals(3L, r.active); assertEquals(5L, r.standby)
        val solo = GatewayModel.pick(listOf(Candidate(3, a())))
        assertEquals(3L, solo.active); assertNull(solo.standby)
    }

    @Test fun `every phone computes the same answer regardless of the order it heard announces`() {
        val c = listOf(Candidate(4, a(battery = 70)), Candidate(2, a(battery = 70)), Candidate(8, a(metered = true)))
        assertEquals(GatewayModel.pick(c).active, GatewayModel.pick(c.reversed()).active)
    }

    @Test fun `the active keeps its seat against a marginally better phone but not a much better one`() {
        val prev = Candidate(1, a(battery = 50)); val slightly = Candidate(2, a(battery = 55)); val much = Candidate(3, a(charging = true, battery = 90))
        assertEquals(1L, GatewayModel.pick(listOf(prev, slightly), previousActive = 1L).active)
        assertEquals(3L, GatewayModel.pick(listOf(prev, much), previousActive = 1L).active)
    }

    @Test fun `failover - an explicit uplink loss moves the seat at once, a silent loss within the stale window`() {
        val t = GatewayModel.Tracker()
        t.update(1, a(battery = 90), 0L); t.update(2, a(battery = 60), 0L)
        assertEquals(1L, t.result(1_000L).active); assertEquals(2L, t.result(1_000L).standby)
        // 1 announces uplink=false immediately -> 2 takes over without waiting
        t.update(1, a(uplink = false, battery = 90), 2_000L)
        assertEquals(2L, t.result(2_000L).active)
        // 1 is healthy again and 2 (last heard at t=0) goes silent: after STALE_MS it no longer counts
        t.update(1, a(battery = 90), 12_000L)
        assertEquals(1L, t.result(12_000L).active)
        assertNull(t.result(12_000L).standby)
    }

    @Test fun `stale announces are ignored`() {
        val t = GatewayModel.Tracker(); t.update(7, a(), 0L)
        assertEquals(7L, t.result(GatewayModel.STALE_MS).active)
        assertNull(t.result(GatewayModel.STALE_MS + 1).active)
    }

    @Test fun `data budget caps per day and resets at midnight`() {
        val b = GatewayModel.DataBudget(capBytes = 1_000L)
        assertTrue(b.spend(600, dayKeyNow = 10)); assertEquals(600L, b.used)
        assertFalse(b.spend(500, 10)); assertEquals(600L, b.used)           // refused, nothing recorded
        assertTrue(b.canSpend(400, 10)); assertFalse(b.canSpend(401, 10))
        assertTrue(b.spend(900, dayKeyNow = 11)); assertEquals(900L, b.used)  // new day
        assertTrue(GatewayModel.DataBudget(0L).spend(Long.MAX_VALUE / 4, 1))  // 0 = no cap
    }

    @Test fun `video and live audio never cross a gateway, signed text and PTT may`() {
        for (t in intArrayOf(1, 2, 3, 37, 38, 39, 40)) { assertFalse(GatewayModel.canTunnel(t)); assertTrue(GatewayModel.isVideoOrMedia(t)) }
        for (t in intArrayOf(4, 20, 35, 41, 50)) assertTrue(GatewayModel.canTunnel(t))
        for (t in intArrayOf(48, 49)) assertFalse("PTT goes through the server, not mesh_frame", GatewayModel.canTunnel(t))
        for (t in intArrayOf(7, 25, 44, 45, 46)) assertFalse("type $t is local-only", GatewayModel.canTunnel(t))
    }

    @Test fun `the tunnel counts as one TTL hop`() {
        assertEquals(5, GatewayModel.tunnelTtl(6)); assertNull(GatewayModel.tunnelTtl(1)); assertNull(GatewayModel.tunnelTtl(0))
    }

    @Test fun `loop guard lets a frame through once`() {
        val g = GatewayModel.LoopGuard(ttlMs = 1_000L, capacity = 3)
        assertTrue(g.firstTime("a", 0L)); assertFalse(g.firstTime("a", 500L)); assertTrue(g.firstTime("a", 2_000L))
        listOf("b", "c", "d", "e").forEach { g.firstTime(it, 2_001L) }
        assertTrue(g.firstTime("a", 2_002L))   // evicted by capacity
    }

    // ── A6: failover timing (<= 10 s) and election scoring ──────────────────

    @Test fun `worst-case failover bound is at most 10 seconds`() {
        assertEquals(GatewayModel.STALE_MS + GatewayModel.ANNOUNCE_INTERVAL_MS, GatewayModel.WORST_CASE_FAILOVER_MS)
        assertTrue(GatewayModel.WORST_CASE_FAILOVER_MS <= 10_000L)
    }

    @Test fun `one lost announce does not cause a failover`() {
        // two intervals pass without hearing the active (one announce lost) — it must still count
        assertTrue(2 * GatewayModel.ANNOUNCE_INTERVAL_MS < GatewayModel.STALE_MS)
        val t = GatewayModel.Tracker()
        t.update(1, a(battery = 90), 0L); t.update(2, a(battery = 60), 0L)
        assertEquals(1L, t.result(2 * GatewayModel.ANNOUNCE_INTERVAL_MS).active)
    }

    @Test fun `a silently dead active is replaced within 10 s whatever the phase of the survivor's election step`() {
        val step = GatewayModel.ANNOUNCE_INTERVAL_MS
        for (phase in 0 until step step 250L) {
            val t = GatewayModel.Tracker()
            // phone 1 (best) last announced at t=0 then died; phone 2 keeps announcing every interval and re-elects every step
            t.update(1, a(battery = 90), 0L)
            var now = phase
            var failedOverAt = -1L
            while (now <= 20_000L) {
                t.update(2, a(battery = 60), now)
                if (t.result(now).active == 2L) { failedOverAt = now; break }
                now += step
            }
            assertTrue("phase $phase: failed over at $failedOverAt", failedOverAt in 0..10_000L)
        }
    }

    @Test fun `a standby that is already known takes over the instant the active announces uplink loss`() {
        val t = GatewayModel.Tracker()
        t.update(1, a(battery = 90), 0L); t.update(2, a(battery = 60), 0L)
        assertEquals(2L, t.result(100L).standby)
        t.update(1, a(uplink = false, battery = 90), 200L)
        assertEquals(2L, t.result(200L).active)
    }

    @Test fun `scoring order is unmetered, then charging, then battery, then RTT`() {
        assertTrue(GatewayModel.score(a(metered = false, battery = 1)) > GatewayModel.score(a(metered = true, charging = true, battery = 100, rtt = 1)))
        assertTrue(GatewayModel.score(a(charging = true, battery = 1)) > GatewayModel.score(a(charging = false, battery = 100)))
        assertTrue(GatewayModel.score(a(battery = 80)) > GatewayModel.score(a(battery = 79, rtt = 1)))
        assertTrue(GatewayModel.score(a(rtt = 50)) > GatewayModel.score(a(rtt = 400)))
        assertTrue("unknown RTT scores below any known RTT", GatewayModel.score(a(rtt = 900)) > GatewayModel.score(a(rtt = -1)))
    }
}
