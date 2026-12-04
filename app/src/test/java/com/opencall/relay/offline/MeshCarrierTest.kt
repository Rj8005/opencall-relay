package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** PHASE 6 TRACK A: pure-JVM round-trip tests for [MeshCarrier]'s envelope
 *  encode/decode — same "no Android dependency" spirit as MeshLocationTest. */
class MeshCarrierTest {

    private fun sampleQueued(inner: ByteArray = byteArrayOf(1, 2, 3, 4)) = MeshCarrier.Queued(
        msgId = MeshCarrier.newMsgId(),
        originId = 0x1122334455667788L,
        finalDstId = MeshFrame.BROADCAST_ID,
        innerType = 20, // TYPE_SOS
        createdUnix = 1_700_000_000L,
        expiryMins = 0,
        hopCount = 3,
        inner = inner,
        deliveredTo = mutableSetOf(0xAAL, 0xBBL)
    )

    @Test
    fun `envelope round trips every field except deliveredTo (wire-local, not part of the envelope)`() {
        val q = sampleQueued()
        val bytes = MeshCarrier.encode(q)
        val decoded = MeshCarrier.decode(bytes)!!
        assertEquals(q.msgId, decoded.msgId)
        assertEquals(q.originId, decoded.originId)
        assertEquals(q.finalDstId, decoded.finalDstId)
        assertEquals(q.innerType, decoded.innerType)
        assertEquals(q.createdUnix, decoded.createdUnix)
        assertEquals(q.expiryMins, decoded.expiryMins)
        assertEquals(q.hopCount, decoded.hopCount)
        assertTrue(q.inner.contentEquals(decoded.inner))
    }

    @Test
    fun `empty inner payload round trips`() {
        val q = sampleQueued(inner = ByteArray(0))
        val decoded = MeshCarrier.decode(MeshCarrier.encode(q))!!
        assertEquals(0, decoded.inner.size)
    }

    @Test
    fun `peekMsgId matches the msgId a full decode would produce`() {
        val q = sampleQueued()
        val bytes = MeshCarrier.encode(q)
        assertEquals(MeshCarrier.decode(bytes)!!.msgId, MeshCarrier.peekMsgId(bytes))
    }

    @Test
    fun `truncated buffer returns null instead of throwing`() {
        val full = MeshCarrier.encode(sampleQueued(inner = byteArrayOf(9, 9)))
        for (len in 0 until full.size) {
            val truncated = full.copyOf(len)
            val result = try {
                MeshCarrier.decode(truncated)
            } catch (e: Exception) {
                throw AssertionError("decode threw on truncated length=$len: $e")
            }
            if (len < full.size) assertNull("expected null at truncated length=$len", result)
        }
    }

    @Test
    fun `ack payload round trips to the same msgId`() {
        val msgId = MeshCarrier.newMsgId()
        val payload = MeshCarrier.ackPayload(msgId)
        assertEquals(msgId, MeshCarrier.decodeAckMsgId(payload))
    }

    @Test
    fun `hop count and expiry survive the uint8 and uint16 wire widths`() {
        val q = sampleQueued().copy(hopCount = 255, expiryMins = 65535)
        val decoded = MeshCarrier.decode(MeshCarrier.encode(q))!!
        assertEquals(255, decoded.hopCount)
        assertEquals(65535, decoded.expiryMins)
    }

    // ── A1.3: signed-inner format v2 ─────────────────────────────────────────

    @Test
    fun `signed flag round trips and is carried in the high bit of the innerType byte`() {
        val q = sampleQueued().copy(signed = true)
        val bytes = MeshCarrier.encode(q)
        // msgId(16) + origin(8) + finalDst(8) = offset 32 is the type byte
        assertEquals((20 or 0x80).toByte(), bytes[32])
        val d = MeshCarrier.decode(bytes)!!
        assertTrue(d.signed)
        assertEquals(20.toByte(), d.innerType)
    }

    @Test
    fun `a legacy v1 envelope (flag clear) decodes as unsigned with the same type`() {
        val q = sampleQueued().copy(signed = false)
        val bytes = MeshCarrier.encode(q)
        assertEquals(20.toByte(), bytes[32])
        val d = MeshCarrier.decode(bytes)!!
        assertFalse(d.signed)
        assertEquals(20.toByte(), d.innerType)
    }

    @Test
    fun `signed defaults to false so existing callers keep the legacy format`() {
        assertFalse(sampleQueued().signed)
    }

    @Test
    fun `signed inner keeps its 68-byte trailer through encode and decode`() {
        val inner = ByteArray(10) { it.toByte() } + ByteArray(68) { 0x55 }
        val d = MeshCarrier.decode(MeshCarrier.encode(sampleQueued(inner).copy(signed = true)))!!
        assertTrue(inner.contentEquals(d.inner))
    }

    @Test
    fun `delivery plan - signed inners of any type are always verified`() {
        for (sos in listOf(false, true)) {
            for (legacyOk in listOf(false, true)) {
                assertEquals(
                    MeshCarrier.Companion.DeliveryPlan.VERIFY,
                    MeshCarrier.deliveryPlan(signed = true, isSosFamily = sos, acceptLegacyUnsigned = legacyOk)
                )
            }
        }
    }

    @Test
    fun `delivery plan - a legacy SOS-family inner is still verified, never dispatched unsigned`() {
        assertEquals(
            MeshCarrier.Companion.DeliveryPlan.VERIFY,
            MeshCarrier.deliveryPlan(signed = false, isSosFamily = true, acceptLegacyUnsigned = true)
        )
    }

    @Test
    fun `delivery plan - legacy non-SOS inner is read for one release then dropped`() {
        assertEquals(
            MeshCarrier.Companion.DeliveryPlan.DISPATCH_LEGACY_UNVERIFIED,
            MeshCarrier.deliveryPlan(signed = false, isSosFamily = false, acceptLegacyUnsigned = true)
        )
        assertEquals(
            MeshCarrier.Companion.DeliveryPlan.DROP,
            MeshCarrier.deliveryPlan(signed = false, isSosFamily = false, acceptLegacyUnsigned = false)
        )
    }

    @Test
    fun `PerKeyThrottle fires once per key per interval`() {
        val t = PerKeyThrottle(60_000L)
        assertTrue(t.shouldFire(1L, nowMs = 1_000L))
        assertFalse(t.shouldFire(1L, nowMs = 30_000L))
        assertTrue(t.shouldFire(2L, nowMs = 30_000L))      // independent key
        assertTrue(t.shouldFire(1L, nowMs = 61_000L))      // interval elapsed
    }

    @Test
    fun `A1_8 legacy unsigned carried non-SOS frames are dropped by default`() {
        assertFalse(MeshCarrier.ACCEPT_LEGACY_UNSIGNED_CARRIED)
        assertEquals(
            MeshCarrier.Companion.DeliveryPlan.DROP,
            MeshCarrier.deliveryPlan(signed = false, isSosFamily = false)
        )
        // signed frames and legacy SOS (verified) are unaffected
        assertEquals(MeshCarrier.Companion.DeliveryPlan.VERIFY, MeshCarrier.deliveryPlan(signed = true, isSosFamily = false))
        assertEquals(MeshCarrier.Companion.DeliveryPlan.VERIFY, MeshCarrier.deliveryPlan(signed = false, isSosFamily = true))
    }
}
