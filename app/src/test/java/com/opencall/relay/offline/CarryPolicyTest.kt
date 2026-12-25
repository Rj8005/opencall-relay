package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarryPolicyTest {
    private fun m(id: String, origin: Long = 2, sos: Boolean = false, created: Long = 0, expiry: Int = 0, size: Int = 10, unverified: Boolean = false) =
        CarryPolicy.Meta(id, origin, sos, created, expiry, 0, size, unverified)

    @Test fun zeroExpiryHasAMaximum() {
        assertFalse(CarryPolicy.expired(m("a"), 24 * 3600L))
        assertTrue(CarryPolicy.expired(m("a"), 24 * 3600L + 1))
    }

    @Test fun sosAndUnknownAgeLimits() {
        assertTrue(CarryPolicy.expired(m("s", sos = true, expiry = 65535), 24 * 3600L + 1))
        assertFalse(CarryPolicy.expired(m("u", unverified = true), 600))
        assertTrue(CarryPolicy.expired(m("u", unverified = true), 601))
    }

    @Test fun unknownSenderCaps() {
        val one = List(30) { m("a$it", origin = 5, unverified = true, created = it.toLong()) }
        assertEquals((0 until 10).map { "a$it" }.toSet(), CarryPolicy.overCapacity(one, 1))
        val many = List(150) { m("b$it", origin = it.toLong() + 10, unverified = true, created = it.toLong()) }
        assertEquals(50, CarryPolicy.overCapacity(many, 1).size)
    }

    @Test fun sosHasItsOwnCountAndByteCap() {
        assertEquals(5, CarryPolicy.overCapacity(List(25) { m("s$it", sos = true) }, 1).size)
        assertEquals(1, CarryPolicy.overCapacity(List(5) { m("s$it", sos = true, size = 60 * 1024) }, 1).size)
    }

    @Test fun ownSosSurvivesAFlood() {
        val flood = List(40) { m("f$it", origin = 9, sos = true, created = 100L + it) } + m("mine", origin = 1, sos = true, created = 0)
        assertFalse("mine" in CarryPolicy.overCapacity(flood, 1))
    }

    @Test fun ordinaryCaps() = assertEquals(1, CarryPolicy.overCapacity(List(201) { m("x$it", created = it.toLong()) }, 1).size)
}
