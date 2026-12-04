package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A1.9: live + carried copies of chat / phrase / attachment META are delivered once. */
class MessageDedupeTest {

    private val origin = 0x1122334455667788L
    private val other = 0x0102030405060708L

    @Test
    fun `a chat seen live is a duplicate when its carried copy arrives`() {
        val d = MessageDedupe()
        val body = "hello".toByteArray()
        val live = MessageDedupe.keyFor(MessageDedupe.TYPE_CHAT, origin, body, 1_700_000_000L)!!
        val carried = MessageDedupe.keyFor(MessageDedupe.TYPE_CHAT, origin, body.copyOf(), 1_700_000_000L)!!
        assertEquals(live, carried)
        assertFalse(d.isDuplicate(live, 1_000L))
        assertTrue(d.isDuplicate(carried, 2_000L))
    }

    @Test
    fun `the same text sent twice at different times is NOT a duplicate`() {
        val body = "ok".toByteArray()
        val a = MessageDedupe.keyFor(MessageDedupe.TYPE_CHAT, origin, body, 1_700_000_000L)
        val b = MessageDedupe.keyFor(MessageDedupe.TYPE_CHAT, origin, body, 1_700_000_005L)
        assertNotEquals(a, b)
    }

    @Test
    fun `same text from a different origin is not a duplicate`() {
        val body = "ok".toByteArray()
        assertNotEquals(
            MessageDedupe.keyFor(MessageDedupe.TYPE_CHAT, origin, body, 5L),
            MessageDedupe.keyFor(MessageDedupe.TYPE_CHAT, other, body, 5L)
        )
    }

    @Test
    fun `phrase key is origin plus code and seq`() {
        val p = byteArrayOf(3, 0, 0, 0, 9)
        val k = MessageDedupe.keyFor(MessageDedupe.TYPE_PHRASE, origin, p, null)!!
        assertEquals(k, MessageDedupe.keyFor(MessageDedupe.TYPE_PHRASE, origin, p.copyOf(), 123L))
        assertNotEquals(k, MessageDedupe.keyFor(MessageDedupe.TYPE_PHRASE, origin, byteArrayOf(3, 0, 0, 0, 10), null))
        assertNotEquals(k, MessageDedupe.keyFor(MessageDedupe.TYPE_PHRASE, other, p, null))
    }

    @Test
    fun `attachment META key is origin plus the 16-byte msgId, independent of the rest`() {
        val id = ByteArray(16) { it.toByte() }
        val a = id + byteArrayOf(1, 0, 0, 0, 5)
        val b = id + byteArrayOf(2, 9, 9, 9, 9, 9)
        assertEquals(
            MessageDedupe.keyFor(MessageDedupe.TYPE_ATTACHMENT_META, origin, a, null),
            MessageDedupe.keyFor(MessageDedupe.TYPE_ATTACHMENT_META, origin, b, null)
        )
        assertNull(MessageDedupe.keyFor(MessageDedupe.TYPE_ATTACHMENT_META, origin, ByteArray(15), null))
    }

    @Test
    fun `other types are never deduped`() {
        assertNull(MessageDedupe.keyFor(20, origin, byteArrayOf(1), 1L))
        assertNull(MessageDedupe.keyFor(1, origin, byteArrayOf(1), 1L))
    }

    @Test
    fun `keys expire after 30 minutes`() {
        val d = MessageDedupe()
        assertFalse(d.isDuplicate("k", 0L))
        assertTrue(d.isDuplicate("k", MessageDedupe.TTL_MS))
        assertFalse(d.isDuplicate("k", MessageDedupe.TTL_MS + 1_000L + MessageDedupe.TTL_MS))
    }

    @Test
    fun `the table is bounded`() {
        val d = MessageDedupe(ttlMs = 1_000_000L, capacity = 4)
        (1..10).forEach { d.isDuplicate("k$it", it.toLong()) }
        assertEquals(4, d.size)
        assertFalse(d.isDuplicate("k1", 20L)) // evicted, so seen as new again
    }
}
