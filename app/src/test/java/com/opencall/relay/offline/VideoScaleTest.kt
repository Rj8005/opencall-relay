package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Test

class VideoScaleTest {
    private val good = AdaptiveLadder.Sample(rttMs = 40, queueAgeMs = 20, cryptoAvgMs = 0.3)
    private val highRtt = AdaptiveLadder.Sample(rttMs = 400, queueAgeMs = 20, cryptoAvgMs = 0.3)
    private fun AdaptiveLadder.feed(s: AdaptiveLadder.Sample, fromMs: Long, seconds: Int): Long {
        var t = fromMs; repeat(seconds) { update(s, t); t += 1_000 }; return t
    }

    // ── ladder ───────────────────────────────────────────────────────────────
    @Test fun `RTT over 250 ms steps down only after 5 s sustained and at most once per 10 s`() {
        val l = AdaptiveLadder(); var t = 0L
        t = l.feed(highRtt, t, 4); assertEquals(AdaptiveLadder.Level.P720_30, l.level)       // 4 s: not yet
        t = l.feed(highRtt, t, 1); assertEquals(AdaptiveLadder.Level.P540_24, l.level)       // 5th sample
        t = l.feed(highRtt, t, 9); assertEquals(AdaptiveLadder.Level.P540_24, l.level)       // < 10 s since the step
        t = l.feed(highRtt, t, 2); assertEquals(AdaptiveLadder.Level.P360_15, l.level)
        t = l.feed(highRtt, t, 60); assertEquals(AdaptiveLadder.Level.P360_15, l.level)     // 400 ms is slow, not failed: video stays on
        assertTrue(l.level.videoOn)
    }

    @Test fun `audio only only after the link has failed for 10 s`() {
        val dead = AdaptiveLadder.Sample(rttMs = 3_000, queueAgeMs = 2_000, cryptoAvgMs = 0.3)
        val l = AdaptiveLadder(level = AdaptiveLadder.Level.P360_15); var t = 0L
        t = l.feed(dead, t, 9); assertEquals(AdaptiveLadder.Level.P360_15, l.level)
        l.feed(dead, t, 3); assertEquals(AdaptiveLadder.Level.AUDIO_ONLY, l.level)
    }

    @Test fun `one RTT spike is a median outlier and never steps down`() {
        val l = AdaptiveLadder(); var t = 0L
        repeat(30) { t = l.feed(good, t, 2); l.update(AdaptiveLadder.Sample(900, 20, 0.3), t); t += 1_000 }
        assertEquals(AdaptiveLadder.Level.P720_30, l.level)
    }

    @Test fun `a new call starts at the top level after force`() {
        val l = AdaptiveLadder(level = AdaptiveLadder.Level.AUDIO_ONLY)
        l.force(AdaptiveLadder.Level.P720_30, 0L)
        assertEquals(AdaptiveLadder.Level.P720_30, l.level)
        l.feed(good, 1_000, 60); assertEquals(AdaptiveLadder.Level.P720_30, l.level)
    }

    @Test fun `single or short spikes never step down`() {
        val l = AdaptiveLadder(); var t = 0L
        repeat(20) { t = l.feed(highRtt, t, 3); t = l.feed(good, t, 2) }                      // 3 s bad, 2 s good, forever
        assertEquals(AdaptiveLadder.Level.P720_30, l.level)
        l.update(AdaptiveLadder.Sample(40, 20, 9.0), t); assertEquals(AdaptiveLadder.Level.P720_30, l.level)   // one 9 ms crypto sample
    }

    @Test fun `good link never steps down - rtt 59 queue 0 crypto 2_11 for 10 minutes`() {
        val l = AdaptiveLadder()
        l.feed(AdaptiveLadder.Sample(59, 0, 2.11), 0, 600)
        assertEquals(AdaptiveLadder.Level.P720_30, l.level)
    }

    @Test fun `queue age over 300 ms and sustained crypto cost step down`() {
        val q = AdaptiveLadder(); q.feed(AdaptiveLadder.Sample(50, 900, 0.3), 0, 2); assertEquals(AdaptiveLadder.Level.P540_24, q.level)
        val c = AdaptiveLadder(); c.feed(AdaptiveLadder.Sample(50, 10, 6.0), 0, 9); assertEquals(AdaptiveLadder.Level.P720_30, c.level)
        c.feed(AdaptiveLadder.Sample(50, 10, 6.0), 9_000, 2); assertEquals(AdaptiveLadder.Level.P540_24, c.level)
    }

    @Test fun `recovers up one level per 20 s of stable conditions`() {
        val l = AdaptiveLadder(level = AdaptiveLadder.Level.AUDIO_ONLY)
        var t = 0L
        t = l.feed(good, t, 19); assertEquals(AdaptiveLadder.Level.AUDIO_ONLY, l.level)
        t = l.feed(good, t, 2); assertEquals(AdaptiveLadder.Level.P360_15, l.level)
        t = l.feed(good, t, 19); assertEquals(AdaptiveLadder.Level.P360_15, l.level)
        t = l.feed(good, t, 2); assertEquals(AdaptiveLadder.Level.P540_24, l.level)
        t = l.feed(good, t, 21); assertEquals(AdaptiveLadder.Level.P720_30, l.level)
        l.feed(good, t, 100); assertEquals(AdaptiveLadder.Level.P720_30, l.level)
    }

    @Test fun `a non-stable sample restarts the stable clock`() {
        val l = AdaptiveLadder(level = AdaptiveLadder.Level.P540_24); var t = 0L
        t = l.feed(good, t, 15)
        t = l.feed(AdaptiveLadder.Sample(rttMs = 200, queueAgeMs = 20, cryptoAvgMs = 0.3), t, 3)   // between up and down thresholds (median 200): hold
        t = l.feed(good, t, 15); assertEquals(AdaptiveLadder.Level.P540_24, l.level)
        l.feed(good, t, 8); assertEquals(AdaptiveLadder.Level.P720_30, l.level)
    }

    @Test fun `force restores a level and blocks another step for 10 s`() {
        val l = AdaptiveLadder(); var t = l.feed(highRtt, 0, 5)
        assertEquals(AdaptiveLadder.Level.P540_24, l.level)
        l.force(AdaptiveLadder.Level.P720_30, t)
        assertEquals(AdaptiveLadder.Level.P720_30, l.level)
        l.feed(highRtt, t, 5); assertEquals(AdaptiveLadder.Level.P720_30, l.level)             // within 10 s of force
    }

    // ── tile cap ─────────────────────────────────────────────────────────────
    @Test fun `tile cap follows device budget, hard max and thermal state`() {
        assertEquals(6, TileCap.effective(9, 0)); assertEquals(3, TileCap.effective(3, 0))
        assertEquals(4, TileCap.effective(9, 2)); assertEquals(2, TileCap.effective(9, 3)); assertEquals(2, TileCap.effective(9, 5))
        assertEquals(1, TileCap.effective(1, 3))
    }

    // ── forwarding rule: 8 devices ───────────────────────────────────────────
    private class Client(val id: Long, val sub: Set<Long>?, val subLow: Set<Long>?)

    @Test fun `8 devices - each client receives exactly 1 high stream and the visible lows`() {
        val all = (1L..8L).toList()
        val speaker = 3L
        val clients = all.map { me ->
            val visible = all.filter { it != me }                                   // 7 other tiles, all under the cap
            val (high, low) = OfflineMediaTransport.splitHighLow(visible, pin = null, activeSpeakerId = speaker, simulcastActive = true)
            Client(me, high, low)
        }
        for (c in clients) {
            val high = all.filter { it != c.id && VideoForward.high(c.sub, it) }
            val low = all.filter { it != c.id && VideoForward.low(c.subLow, true, it) }
            assertEquals("client ${c.id} high streams", 1, high.size)
            assertEquals("client ${c.id} low streams", 6, low.size)
            assertTrue("no stream twice", high.intersect(low.toSet()).isEmpty())
            assertEquals("every other tile covered exactly once", all.filter { it != c.id }.toSet(), (high + low).toSet())
            if (c.id != speaker) assertEquals(listOf(speaker), high)               // the active speaker, in high
        }
    }

    @Test fun `with a cap of 4 tiles only 4 streams are delivered, none for hidden peers`() {
        val ranked = listOf(3L, 5L, 2L, 7L, 8L, 6L, 4L)
        val visible = ranked.take(TileCap.effective(9, 2))
        val (high, low) = OfflineMediaTransport.splitHighLow(visible, null, 3L, true)
        val delivered = (1L..8L).filter { VideoForward.high(high, it) || VideoForward.low(low, true, it) }
        assertEquals(visible.toSet(), delivered.toSet()); assertEquals(1, high.size)
    }

    @Test fun `forwarding defaults - never subscribed means all high, no low`() {
        assertTrue(VideoForward.high(null, 9)); assertFalse(VideoForward.high(emptySet(), 9))
        assertFalse(VideoForward.low(null, true, 9)); assertFalse(VideoForward.low(setOf(9L), false, 9)); assertTrue(VideoForward.low(setOf(9L), true, 9))
    }

    // ── retry / band ─────────────────────────────────────────────────────────
    @Test fun `decoder configure retries back off then give up`() {
        assertEquals(listOf<Long?>(300, 1000, 2000, null), (0..3).map { DecoderRetry.delayMs(it) })
    }

    @Test fun `band plan asks 5 GHz first only when supported and falls back to 2_4`() {
        assertEquals(BandPlan.Band.GHZ_5, BandPlan.first(supports5 = true, forced24 = false))
        assertEquals(BandPlan.Band.GHZ_2_4, BandPlan.first(supports5 = false, forced24 = false))
        assertEquals(BandPlan.Band.GHZ_2_4, BandPlan.first(supports5 = true, forced24 = true))
        assertEquals(BandPlan.Band.GHZ_2_4, BandPlan.afterFailure(BandPlan.Band.GHZ_5)); assertNull(BandPlan.afterFailure(BandPlan.Band.GHZ_2_4))
    }
}
