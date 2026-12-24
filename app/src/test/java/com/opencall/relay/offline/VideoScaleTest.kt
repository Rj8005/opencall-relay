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
    @Test fun `RTT over 250 ms steps 720p30 to 540p24 to 360p15 to audio only`() {
        val l = AdaptiveLadder(); var t = 0L
        assertEquals(AdaptiveLadder.Level.P720_30, l.level)
        t = l.feed(highRtt, t, 2); assertEquals(AdaptiveLadder.Level.P540_24, l.level)
        t = l.feed(highRtt, t, 4); assertEquals(AdaptiveLadder.Level.P360_15, l.level)
        t = l.feed(highRtt, t, 4); assertEquals(AdaptiveLadder.Level.AUDIO_ONLY, l.level)
        l.feed(highRtt, t, 10); assertEquals(AdaptiveLadder.Level.AUDIO_ONLY, l.level)       // floor
        assertFalse(l.level.videoOn)
    }

    @Test fun `a single bad sample does not step down`() {
        val l = AdaptiveLadder(); l.update(highRtt, 0); l.update(good, 1_000); l.update(highRtt, 2_000)
        assertEquals(AdaptiveLadder.Level.P720_30, l.level)
    }

    @Test fun `queue age and crypto budget also step down`() {
        val q = AdaptiveLadder(); q.feed(AdaptiveLadder.Sample(50, 900, 0.3), 0, 2); assertEquals(AdaptiveLadder.Level.P540_24, q.level)
        val c = AdaptiveLadder(); c.feed(AdaptiveLadder.Sample(50, 10, 6.0), 0, 2); assertEquals(AdaptiveLadder.Level.P540_24, c.level)
    }

    @Test fun `steps back up slowly - one level per 30 s of continuous good conditions`() {
        val l = AdaptiveLadder(level = AdaptiveLadder.Level.AUDIO_ONLY)
        var t = 0L
        t = l.feed(good, t, 29); assertEquals(AdaptiveLadder.Level.AUDIO_ONLY, l.level)
        t = l.feed(good, t, 2); assertEquals(AdaptiveLadder.Level.P360_15, l.level)
        t = l.feed(good, t, 29); assertEquals(AdaptiveLadder.Level.P360_15, l.level)
        t = l.feed(good, t, 2); assertEquals(AdaptiveLadder.Level.P540_24, l.level)
        t = l.feed(good, t, 31); assertEquals(AdaptiveLadder.Level.P720_30, l.level)
        l.feed(good, t, 100); assertEquals(AdaptiveLadder.Level.P720_30, l.level)
    }

    @Test fun `a bad sample in the middle restarts the good-time clock`() {
        val l = AdaptiveLadder(level = AdaptiveLadder.Level.P540_24); var t = 0L
        t = l.feed(good, t, 20)
        t = l.feed(AdaptiveLadder.Sample(rttMs = 200, queueAgeMs = 20, cryptoAvgMs = 0.3), t, 1)   // between up and down thresholds: hold
        t = l.feed(good, t, 20); assertEquals(AdaptiveLadder.Level.P540_24, l.level)               // 20 s since the dip < 30
        l.feed(good, t, 12); assertEquals(AdaptiveLadder.Level.P720_30, l.level)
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
        assertEquals(listOf<Long?>(200, 400, 800, 1600, 3200, null), (0..5).map { DecoderRetry.delayMs(it) })
    }

    @Test fun `band plan asks 5 GHz first only when supported and falls back to 2_4`() {
        assertEquals(BandPlan.Band.GHZ_5, BandPlan.first(supports5 = true, forced24 = false))
        assertEquals(BandPlan.Band.GHZ_2_4, BandPlan.first(supports5 = false, forced24 = false))
        assertEquals(BandPlan.Band.GHZ_2_4, BandPlan.first(supports5 = true, forced24 = true))
        assertEquals(BandPlan.Band.GHZ_2_4, BandPlan.afterFailure(BandPlan.Band.GHZ_5)); assertNull(BandPlan.afterFailure(BandPlan.Band.GHZ_2_4))
    }
}
