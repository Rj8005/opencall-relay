package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayAndKeyIssuerTest {
    @Test fun signaturesAreRememberedForFiveMinutes() {
        var now = 1_000L
        val c = SeenSignatureCache(SeenSignatureCache.DEFAULT_CAPACITY, clock = { now })
        assertTrue(c.recordIfAbsent("a"))
        now += SeenSignatureCache.DEFAULT_TTL_MS - 1
        assertTrue(c.contains("a"))
        now += 2
        assertFalse(c.contains("a"))
        assertEquals(0, c.size)
    }

    @Test fun holds8192() {
        val c = SeenSignatureCache(SeenSignatureCache.DEFAULT_CAPACITY)
        repeat(SeenSignatureCache.DEFAULT_CAPACITY + 1) { c.recordIfAbsent("s$it") }
        assertEquals(8192, c.size)
        assertFalse(c.contains("s0"))
    }

    @Test fun aNewGroupKeyNeedsTheOwnerOrAVerifiedHost() {
        assertTrue(GroupKeyIssuer.allowed(5L, ownerId = 5L, verified = false))
        assertTrue(GroupKeyIssuer.allowed(5L, ownerId = null, verified = true))
        assertFalse(GroupKeyIssuer.allowed(5L, ownerId = 9L, verified = false))
        assertFalse(GroupKeyIssuer.allowed(5L, ownerId = null, verified = false))
    }
}
