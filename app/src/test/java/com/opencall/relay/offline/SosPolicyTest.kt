package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Test

class SosPolicyTest {
    @Test fun `sender repeats every 30 s until all known peers acked, then 60 s flagged updates`() {
        assertEquals(30_000L, SosPolicy.nextIntervalMs(0, 1)); assertFalse(SosPolicy.isUpdateFrame(0, 1))
        assertEquals(30_000L, SosPolicy.nextIntervalMs(2, 3))
        assertEquals(60_000L, SosPolicy.nextIntervalMs(3, 3)); assertTrue(SosPolicy.isUpdateFrame(3, 3))
        assertTrue(SosPolicy.UPDATE_INTERVAL_MS >= 60_000L)
    }

    @Test fun `with nobody known the sender keeps the alert cadence, and a new peer restores it`() {
        assertEquals(30_000L, SosPolicy.nextIntervalMs(0, 0))
        assertEquals(60_000L, SosPolicy.nextIntervalMs(1, 1))
        assertEquals(30_000L, SosPolicy.nextIntervalMs(1, 2))     // a second phone joined and has not acked
    }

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
}
