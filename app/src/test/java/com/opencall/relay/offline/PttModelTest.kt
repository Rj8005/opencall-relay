package com.opencall.relay.offline

import com.opencall.relay.offline.PttModel.Op
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PttModelTest {
    @Test fun `ctrl codec round trips and is 19 bytes`() {
        val c = PttModel.Ctrl(0x1122L, Op.GRANT, 0x55L, 513)
        val b = PttModel.encodeCtrl(c)
        assertEquals(19, b.size)
        val d = PttModel.decodeCtrl(b)!!
        assertEquals(0x1122L, d.channel); assertEquals(Op.GRANT, d.op); assertEquals(0x55L, d.holder); assertEquals(513, d.seq)
        assertNull(PttModel.decodeCtrl(ByteArray(18))); assertNull(PttModel.decodeCtrl(b.copyOf().also { it[8] = 9 }))
    }

    @Test fun `audio and server audio codecs`() {
        val opus = ByteArray(40) { it.toByte() }
        val a = PttModel.decodeAudio(PttModel.encodeAudio(65535, opus))!!
        assertEquals(65535, a.seq); assertArrayEquals(opus, a.opus)
        assertNull(PttModel.decodeAudio(ByteArray(2)))
        val s = PttModel.decodeServerAudio(PttModel.encodeServerAudio(0xABCDL, 7, opus))!!
        assertEquals(0xABCDL, s.channel); assertEquals(7, s.seq); assertArrayEquals(opus, s.opus)
        assertEquals(0x50.toByte(), PttModel.encodeServerAudio(1, 1, opus)[0])
        assertNull(PttModel.decodeServerAudio(byteArrayOf(0x51) + ByteArray(20)))
    }

    @Test fun `one speaker per channel`() {
        val f = PttModel.Floor(1L)
        assertEquals(Op.GRANT, f.request(10, 0).op)
        val denied = f.request(20, 100)
        assertEquals(Op.DENY, denied.op); assertEquals(10L, denied.holder)
        assertTrue(f.mayPlay(10)); assertFalse(f.mayPlay(20))
        assertNull(f.release(20))                    // a non-holder cannot release
        assertEquals(Op.RELEASE, f.release(10)!!.op)
        assertEquals(Op.GRANT, f.request(20, 200).op)
    }

    @Test fun `a turn ends after 30 seconds and the next request wins the floor`() {
        val f = PttModel.Floor(1L)
        f.request(10, 0)
        assertNull(f.tick(29_999)); assertEquals(Op.RELEASE, f.tick(30_000)!!.op)
        assertFalse(f.busy)
        f.request(10, 0)
        assertEquals(Op.GRANT, f.request(20, 30_001).op)       // request after expiry takes the floor without an explicit tick
    }

    @Test fun `the holder asking again keeps the floor, new turns get a new sequence`() {
        val f = PttModel.Floor(1L)
        val s1 = f.request(10, 0).seq
        assertEquals(s1, f.request(10, 5).seq)
        f.release(10); assertTrue(f.request(10, 10).seq != s1)
    }

    @Test fun `the server decision wins on a bridged group`() {
        val f = PttModel.Floor(1L)
        f.request(10, 0)
        f.applyServer(Op.GRANT, 77L, 100)                      // server says 77 holds the floor
        assertTrue(f.mayPlay(77)); assertFalse(f.mayPlay(10))
        f.applyServer(Op.RELEASE, 0L, 200); assertFalse(f.busy)
        f.applyServer(Op.DENY, 5L, 300); assertFalse(f.busy)    // a deny changes nothing locally
    }

    private val f = ByteArray(1)

    @Test fun `jitter buffer holds ~200 ms then plays in order`() {
        val j = PttModel.Jitter()
        for (s in 0 until 9) { j.push(s, byteArrayOf(s.toByte())); assertNull("still filling at $s", j.poll()) }
        j.push(9, byteArrayOf(9))
        for (s in 0 until 10) assertEquals(s.toByte(), j.poll()!![0])
        assertNull(j.poll())
    }

    @Test fun `out of order frames are reordered, duplicates and late frames dropped`() {
        val j = PttModel.Jitter(target = 3)
        j.push(2, byteArrayOf(2)); j.push(0, byteArrayOf(0)); assertTrue(j.push(1, byteArrayOf(1)))
        assertFalse(j.push(1, byteArrayOf(1)))                          // duplicate
        assertEquals(0.toByte(), j.poll()!![0]); assertEquals(1.toByte(), j.poll()!![0])
        assertFalse(j.push(0, byteArrayOf(0)))                          // late: slot already played
    }

    @Test fun `a lost frame is skipped once the buffer is full behind it`() {
        val j = PttModel.Jitter(target = 3)
        j.push(0, byteArrayOf(0)); j.push(1, byteArrayOf(1)); j.push(2, byteArrayOf(2))
        assertEquals(0.toByte(), j.poll()!![0]); assertEquals(1.toByte(), j.poll()!![0]); assertEquals(2.toByte(), j.poll()!![0])
        j.push(4, byteArrayOf(4)); j.push(5, byteArrayOf(5)); j.push(6, byteArrayOf(6))   // 3 is lost
        assertNull(j.poll())                                                                 // gap tick
        assertEquals(4.toByte(), j.poll()!![0])
    }

    @Test fun `sequence numbers wrap at 65535`() {
        val j = PttModel.Jitter(target = 2)
        j.push(65534, byteArrayOf(1)); j.push(65535, byteArrayOf(2)); j.push(0, byteArrayOf(3)); j.push(1, byteArrayOf(4))
        assertEquals(1.toByte(), j.poll()!![0]); assertEquals(2.toByte(), j.poll()!![0]); assertEquals(3.toByte(), j.poll()!![0]); assertEquals(4.toByte(), j.poll()!![0])
        assertNotNull(f)
    }
}
