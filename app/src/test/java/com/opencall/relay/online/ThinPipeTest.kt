package com.opencall.relay.online

import com.opencall.relay.online.ThinPipe.Mode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinPipeTest {
    @Test fun `modes`() {
        assertEquals(Mode.NORMAL, ThinPipe.mode(metered = false, rttMs = 120, bandwidthConstrained = false, satellite = false))
        assertEquals(Mode.NORMAL, ThinPipe.mode(false, -1, false, false))                         // RTT unknown is not slow
        assertEquals(Mode.THIN, ThinPipe.mode(true, 50, false, false))                            // metered uplink
        assertEquals(Mode.THIN, ThinPipe.mode(false, 801, false, false))                          // RTT > 800 ms
        assertEquals(Mode.NORMAL, ThinPipe.mode(false, 800, false, false))
        assertEquals(Mode.TEXT_ONLY, ThinPipe.mode(false, 50, bandwidthConstrained = true, satellite = false))
        assertEquals(Mode.TEXT_ONLY, ThinPipe.mode(false, 50, false, satellite = true))
        assertEquals(Mode.TEXT_ONLY, ThinPipe.mode(true, 5000, true, true))                       // constrained beats thin
    }

    @Test fun `what each mode allows`() {
        assertTrue(ThinPipe.allowsVoice(Mode.NORMAL) && ThinPipe.allowsVoice(Mode.THIN)); assertFalse(ThinPipe.allowsVoice(Mode.TEXT_ONLY))
        assertFalse(ThinPipe.allowsCalls(Mode.TEXT_ONLY)); assertTrue(ThinPipe.allowsCalls(Mode.THIN))
        assertTrue(ThinPipe.voiceMustBeOpusThin(Mode.THIN)); assertFalse(ThinPipe.voiceMustBeOpusThin(Mode.NORMAL))
        assertTrue(ThinPipe.THIN_OPUS_BITRATE in 6_000..8_000)
    }

    @Test fun `text goes before voice when thin, plain age order otherwise`() {
        data class It(val text: Boolean, val t: Long)
        val items = listOf(It(false, 1), It(true, 3), It(false, 2), It(true, 4))
        assertEquals(listOf(3L, 4L, 1L, 2L), ThinPipe.order(items, Mode.THIN, { it.text }, { it.t }).map { it.t })
        assertEquals(listOf(1L, 2L, 3L, 4L), ThinPipe.order(items, Mode.NORMAL, { it.text }, { it.t }).map { it.t })
    }

    @Test fun `ogg opus muxer produces valid pages and the packets come back unchanged`() {
        val packets = (0 until 60).map { i -> ByteArray(20 + i % 7) { (i + it).toByte() } }
        val ogg = OggOpus.mux(packets)
        assertEquals("OggS", String(ogg, 0, 4))
        assertEquals("OpusHead", String(ogg, 28, 8))                       // first page body starts after 27 header + 1 lacing byte
        assertEquals(60, OggOpus.demux(ogg).size)
        OggOpus.demux(ogg).forEachIndexed { i, p -> assertArrayEquals(packets[i], p) }
        // last page carries the end-of-stream flag and the granule = packets * 960
        var pos = 0; var last = 0; var lastGranule = 0L
        while (pos < ogg.size) {
            last = ogg[pos + 5].toInt() and 0xFF
            lastGranule = java.nio.ByteBuffer.wrap(ogg, pos + 6, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).long
            val nseg = ogg[pos + 26].toInt() and 0xFF
            var len = 0; for (s in 0 until nseg) len += ogg[pos + 27 + s].toInt() and 0xFF
            pos += 27 + nseg + len
        }
        assertEquals(0x04, last); assertEquals(60L * 960, lastGranule)
    }

    @Test fun `every ogg page crc verifies`() {
        val ogg = OggOpus.mux(List(30) { ByteArray(25) { b -> b.toByte() } })
        var pos = 0
        while (pos < ogg.size) {
            val nseg = ogg[pos + 26].toInt() and 0xFF
            var len = 0; for (s in 0 until nseg) len += ogg[pos + 27 + s].toInt() and 0xFF
            val total = 27 + nseg + len
            val page = ogg.copyOfRange(pos, pos + total)
            val stored = java.nio.ByteBuffer.wrap(page, 22, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            java.nio.ByteBuffer.wrap(page).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(22, 0)
            assertEquals(stored, OggOpus.crc32(page))
            pos += total
        }
    }

    @Test fun `ogg crc matches a known vector`() {
        // CRC-32/OGG ("MPEG-2 without final xor reversal") of "123456789" is 0x89A1897F
        assertEquals(0x89A1897F.toInt(), OggOpus.crc32("123456789".toByteArray()))
    }
}
