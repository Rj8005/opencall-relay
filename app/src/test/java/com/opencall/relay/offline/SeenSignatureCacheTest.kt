package com.opencall.relay.offline

import com.opencall.relay.offline.SeenSignatureCache.Admit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A1.2: the admission order is pubkey lookup -> verify -> record seen. */
class SeenSignatureCacheTest {

    @Test
    fun `a valid frame is accepted and then rejected as a replay`() {
        val c = SeenSignatureCache(8)
        assertEquals(Admit.ACCEPTED, SeenSignatureCache.admit(c, "sigA", true) { true })
        assertEquals(Admit.REPLAY, SeenSignatureCache.admit(c, "sigA", true) { true })
    }

    @Test
    fun `a forged frame never takes a cache slot`() {
        val c = SeenSignatureCache(8)
        assertEquals(Admit.BAD_SIGNATURE, SeenSignatureCache.admit(c, "forged", true) { false })
        assertEquals(0, c.size)
        assertFalse(c.contains("forged"))
    }

    @Test
    fun `forged frames cannot evict a real entry`() {
        val c = SeenSignatureCache(2)
        assertEquals(Admit.ACCEPTED, SeenSignatureCache.admit(c, "real", true) { true })
        repeat(50) { i -> SeenSignatureCache.admit(c, "forged$i", true) { false } }
        assertTrue(c.contains("real"))
        assertEquals(1, c.size)
    }

    @Test
    fun `an unknown pubkey is reported without recording, so the retry succeeds`() {
        val c = SeenSignatureCache(8)
        var verifyCalls = 0
        assertEquals(Admit.UNKNOWN_PUBKEY, SeenSignatureCache.admit(c, "sigQ", false) { verifyCalls++; true })
        assertEquals(0, verifyCalls)
        assertEquals(0, c.size)
        // pubkey now known: the SAME frame is retried and must be accepted, not seen as its own replay
        assertEquals(Admit.ACCEPTED, SeenSignatureCache.admit(c, "sigQ", true) { true })
    }

    @Test
    fun `a replay is rejected before verify runs`() {
        val c = SeenSignatureCache(8)
        SeenSignatureCache.admit(c, "sigR", true) { true }
        var verifyCalls = 0
        assertEquals(Admit.REPLAY, SeenSignatureCache.admit(c, "sigR", true) { verifyCalls++; true })
        assertEquals(0, verifyCalls)
    }

    @Test
    fun `contains never inserts and recordIfAbsent reports first-writer-wins`() {
        val c = SeenSignatureCache(8)
        assertFalse(c.contains("x"))
        assertEquals(0, c.size)
        assertTrue(c.recordIfAbsent("x"))
        assertFalse(c.recordIfAbsent("x"))
    }

    @Test
    fun `capacity evicts the oldest verified signature`() {
        val c = SeenSignatureCache(2)
        SeenSignatureCache.admit(c, "a", true) { true }
        SeenSignatureCache.admit(c, "b", true) { true }
        SeenSignatureCache.admit(c, "c", true) { true }
        assertFalse(c.contains("a"))
        assertTrue(c.contains("b"))
        assertTrue(c.contains("c"))
    }
}
