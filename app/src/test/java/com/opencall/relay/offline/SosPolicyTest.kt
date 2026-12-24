package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Test

class SosPolicyTest {
    @Test fun `receiver - first is an alert, later copies of the same episode are silent updates`() {
        assertEquals(SosPolicy.Kind.FIRST, SosPolicy.classify(null, true))
        assertEquals(SosPolicy.Kind.UPDATE, SosPolicy.classify(true, true))
        assertEquals(SosPolicy.Kind.FIRST, SosPolicy.classify(false, true))       // cleared, then raised again: a new episode
        assertEquals(SosPolicy.Kind.FIRST, SosPolicy.classify(true, false))       // CLEAR is never an "update"
    }

    @Test fun `a flagged update with no prior entry is still a first alert`() =
        assertEquals(SosPolicy.Kind.FIRST, SosPolicy.classify(null, true))

    @Test fun `flagged refreshes are not re-acked, alerts are`() {
        assertTrue(SosPolicy.shouldAck(true, false, SosPolicy.Kind.FIRST))
        assertTrue(SosPolicy.shouldAck(true, false, SosPolicy.Kind.UPDATE))
        assertFalse(SosPolicy.shouldAck(true, true, SosPolicy.Kind.UPDATE))
        assertTrue(SosPolicy.shouldAck(true, true, SosPolicy.Kind.FIRST))         // we had missed the original
        assertFalse(SosPolicy.shouldAck(false, false, SosPolicy.Kind.FIRST))      // never ack a CLEAR
    }

    @Test fun `beacon mode never auto-engages in a group or while charging, never duty-cycles a call`() {
        assertTrue(SosPolicy.beaconMayAutoEngage(groupConnected = false, charging = false))
        assertFalse(SosPolicy.beaconMayAutoEngage(groupConnected = true, charging = false))
        assertFalse(SosPolicy.beaconMayAutoEngage(groupConnected = false, charging = true))
        assertFalse(SosPolicy.beaconMayAutoEngage(groupConnected = true, charging = true))
        assertFalse(SosPolicy.mayDutyCycleLinks(callActive = true))
        assertTrue(SosPolicy.mayDutyCycleLinks(callActive = false))
    }

    @Test fun `isUpdate flag survives the wire and old payloads decode as not-update`() {
        val base = MeshLocation.noFix(5, 1_700_000_000L)
        assertFalse(MeshLocation.decode(MeshLocation.encode(base))!!.isUpdate)
        val upd = MeshLocation.decode(MeshLocation.encode(base.copy(isUpdate = true)))!!
        assertTrue(upd.isUpdate); assertEquals(5L, upd.msgSeq)
    }

    // ── A27 ──────────────────────────────────────────────────────────────────
    @Test fun `update after alert is silent, by episode id`() {
        val id = SosPolicy.idString(7L, 99L)!!
        val store = SosSeenStore(null)
        assertTrue(store.firstSight(id))
        assertEquals(SosPolicy.Kind.FIRST, SosPolicy.classifyById(true, idSeenBefore = false, previousActive = null, active = true))
        assertFalse(store.firstSight(id))
        assertEquals(SosPolicy.Kind.UPDATE, SosPolicy.classifyById(true, idSeenBefore = true, previousActive = true, active = true))
        // even a carried replay with no live entry yet is an update, never a second alert
        assertEquals(SosPolicy.Kind.UPDATE, SosPolicy.classifyById(true, idSeenBefore = true, previousActive = null, active = true))
    }

    @Test fun `a new episode id is a new alert, an old sender without ids keeps the legacy rule`() {
        assertEquals(SosPolicy.Kind.FIRST, SosPolicy.classifyById(true, idSeenBefore = false, previousActive = true, active = true))
        assertEquals(SosPolicy.Kind.UPDATE, SosPolicy.classifyById(false, false, previousActive = true, active = true))
        assertEquals(SosPolicy.Kind.FIRST, SosPolicy.classifyById(false, false, previousActive = null, active = true))
        assertNull(SosPolicy.idString(7L, 0L))
    }

    @Test fun `duplicate after a process restart is silent`() {
        val f = java.io.File.createTempFile("sos_seen", ".json"); f.delete()
        try {
            val id = SosPolicy.idString(7L, 99L)!!
            assertTrue(SosSeenStore(f).firstSight(id, nowMs = 1_000))
            val afterRestart = SosSeenStore(f)
            assertFalse(afterRestart.firstSight(id, nowMs = 2_000))                    // same SOS again: not a first sight
            assertTrue(afterRestart.firstSight(SosPolicy.idString(7L, 100L)!!, nowMs = 2_000))
            assertTrue(SosSeenStore(f, ttlMs = 10).firstSight(id, nowMs = 1_000_000))   // ... until the 6 h window is long gone
        } finally { f.delete() }
    }

    /** Runs the acked sender's 10 s tick loop over [seconds] with [moveAtSec] -> metres moved since the last frame. */
    private fun updatesSent(seconds: Int, movedAtSec: (Int) -> Double): List<Int> {
        var last = 0; val sent = ArrayList<Int>()
        for (t in 10..seconds step 10) {
            if (SosPolicy.shouldSendUpdate(movedAtSec(t), (t - last) * 1_000L)) { sent.add(t); last = t }
        }
        return sent
    }

    @Test fun `acked and stationary sends no timed repeats - one heartbeat at 120 s`() {
        assertEquals(emptyList<Int>(), updatesSent(110) { 0.0 })
        assertEquals(listOf(120, 240), updatesSent(250) { 0.0 })
    }

    @Test fun `moved more than 25 m sends one update, never faster than 60 s`() {
        assertEquals(emptyList<Int>(), updatesSent(110) { if (it < 50) 30.0 else 0.0 }.filter { it < 60 })   // 30 m at t=40 s: too soon
        assertEquals(listOf(60), updatesSent(100) { if (it >= 20) 30.0 else 0.0 })                           // eligible at 60 s, sent once
        assertEquals(emptyList<Int>(), updatesSent(110) { 25.0 })                                           // 25 m is not "more than"
    }

    @Test fun `distance helper`() {
        val lat = 123_456_000; val lon = 456_789_000                                                        // E7
        assertEquals(0.0, SosPolicy.movedMeters(true, lat, lon, true, lat, lon), 0.01)
        assertEquals(111.2, SosPolicy.movedMeters(true, lat, lon, true, lat + 10_000, lon), 0.5)           // 0.001 deg lat
        assertEquals(0.0, SosPolicy.movedMeters(true, lat, lon, false, 0, 0), 0.0)                          // no fix now: nothing to say
        assertTrue(SosPolicy.movedMeters(false, 0, 0, true, lat, lon) > 25)                                 // first fix after none
    }

    @Test fun `sosId survives the wire, absent id decodes as 0 and non-SOS payloads are unchanged in size`() {
        val base = MeshLocation.noFix(5, 1_700_000_000L)
        assertEquals(0L, MeshLocation.decode(MeshLocation.encode(base))!!.sosId)
        assertEquals(MeshLocation.encode(base).size + 8, MeshLocation.encode(base.copy(sosId = 0x1122334455667788L)).size)
        assertEquals(0x1122334455667788L, MeshLocation.decode(MeshLocation.encode(base.copy(sosId = 0x1122334455667788L)))!!.sosId)
    }
}
