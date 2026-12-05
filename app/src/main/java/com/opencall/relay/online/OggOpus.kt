package com.opencall.relay.online

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A8.1: minimal Ogg Opus muxer (RFC 7845 / RFC 3533) so a thin-pipe voice note is a normal `audio/ogg; codecs=opus` file every browser
 * (and the PWA) can play. Pure, unit-tested: OpusHead page, OpusTags page, then one audio page per [PACKETS_PER_PAGE] 20 ms packets.
 */
object OggOpus {
    const val SAMPLE_RATE = 16000          // input rate recorded; Opus granule positions are always counted at 48 kHz
    private const val PACKETS_PER_PAGE = 25
    private const val SAMPLES_48K_PER_PACKET = 960  // 20 ms
    private const val SERIAL = 0x4F435031

    fun mux(packets: List<ByteArray>, inputRate: Int = SAMPLE_RATE, channels: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        var seq = 0
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray()); put(1); put(channels.toByte()); putShort(0); putInt(inputRate); putShort(0); put(0)
        }.array()
        out.write(page(listOf(head), 0L, 0x02, seq++))
        val tags = ByteBuffer.allocate(8 + 4 + 8 + 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusTags".toByteArray()); putInt(8); put("OpenCall".toByteArray()); putInt(0)
        }.array()
        out.write(page(listOf(tags), 0L, 0x00, seq++))
        var granule = 0L
        var i = 0
        while (i < packets.size) {
            val chunk = packets.subList(i, minOf(i + PACKETS_PER_PAGE, packets.size))
            i += chunk.size
            granule += chunk.size.toLong() * SAMPLES_48K_PER_PACKET
            out.write(page(chunk, granule, if (i >= packets.size) 0x04 else 0x00, seq++))
        }
        return out.toByteArray()
    }

    /** One Ogg page holding whole [packets] (each < 255*255 bytes here, so lacing is simple). */
    fun page(packets: List<ByteArray>, granule: Long, flags: Int, seq: Int): ByteArray {
        val lacing = ByteArrayOutputStream()
        for (p in packets) {
            var n = p.size
            while (n >= 255) { lacing.write(255); n -= 255 }
            lacing.write(n)
        }
        val lace = lacing.toByteArray()
        require(lace.size <= 255) { "too many lacing values for one page" }
        val body = ByteArrayOutputStream().also { o -> packets.forEach { o.write(it) } }.toByteArray()
        val buf = ByteBuffer.allocate(27 + lace.size + body.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OggS".toByteArray()); buf.put(0); buf.put(flags.toByte()); buf.putLong(granule); buf.putInt(SERIAL); buf.putInt(seq)
        buf.putInt(0)            // CRC placeholder
        buf.put(lace.size.toByte()); buf.put(lace); buf.put(body)
        val bytes = buf.array()
        val crc = crc32(bytes)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(22, crc)
        return bytes
    }

    /** Ogg's CRC-32 (polynomial 0x04C11DB7, MSB first, initial 0, no reflection, no final xor). */
    fun crc32(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc and 0x80000000.toInt() != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc
    }

    /** Reads the packets back (tests / sanity checks): all page bodies split by lacing, skipping the two header packets. */
    fun demux(ogg: ByteArray): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        var pos = 0
        val cur = ByteArrayOutputStream()
        while (pos + 27 <= ogg.size) {
            require(String(ogg, pos, 4) == "OggS") { "no capture pattern at $pos" }
            val nseg = ogg[pos + 26].toInt() and 0xFF
            var dataPos = pos + 27 + nseg
            for (s in 0 until nseg) {
                val len = ogg[pos + 27 + s].toInt() and 0xFF
                cur.write(ogg, dataPos, len); dataPos += len
                if (len < 255) { packets.add(cur.toByteArray()); cur.reset() }
            }
            pos = dataPos
        }
        return packets.drop(2)
    }
}
