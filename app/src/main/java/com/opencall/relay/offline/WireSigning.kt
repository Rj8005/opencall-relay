package com.opencall.relay.offline

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Pure (no android.*, no Context) half of the v3 signing wire format: the exact signed material, the
 * timestamp+signature trailer, and node id derivation. Extracted unchanged from [MeshSigner] so the same code is
 * used by production and by the wire conformance tests. See docs/ocp-wire-v3.md section 4.
 */
object WireSigning {
    const val TIMESTAMP_BYTES = 4
    const val SIGNATURE_BYTES = 64
    const val TRAILER_BYTES = TIMESTAMP_BYTES + SIGNATURE_BYTES // 68

    /** Exact bytes covered by a signature: srcId || dstId || type || timestamp(4) || payload. */
    fun buildSignedMaterial(srcId: Long, dstId: Long, type: Byte, timestamp: Long, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + 8 + 1 + 4 + payload.size)
        buf.putLong(srcId)
        buf.putLong(dstId)
        buf.put(type)
        buf.putInt((timestamp and 0xFFFFFFFFL).toInt())
        buf.put(payload)
        return buf.array()
    }

    /** SHA-256(pubkey)[0..8] as a big-endian Long. */
    fun deriveNodeId(pubkey: ByteArray): Long {
        val hash = MessageDigest.getInstance("SHA-256").digest(pubkey)
        return ByteBuffer.wrap(hash, 0, 8).long
    }

    /** payload || timestamp (u32 BE) || signature. */
    fun appendTrailer(payload: ByteArray, timestamp: Long, signature: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(payload.size + TRAILER_BYTES)
        buf.put(payload)
        buf.putInt((timestamp and 0xFFFFFFFFL).toInt())
        buf.put(signature)
        return buf.array()
    }

    class SplitTrailer(val innerPayload: ByteArray, val timestampSec: Long, val signature: ByteArray)

    /** Null for anything shorter than the trailer. */
    fun splitTrailer(payload: ByteArray): SplitTrailer? {
        if (payload.size < TRAILER_BYTES) return null
        val splitAt = payload.size - TRAILER_BYTES
        val inner = payload.copyOfRange(0, splitAt)
        val trailer = ByteBuffer.wrap(payload, splitAt, TRAILER_BYTES)
        val timestamp = trailer.int.toLong() and 0xFFFFFFFFL
        val sig = ByteArray(SIGNATURE_BYTES)
        trailer.get(sig)
        return SplitTrailer(inner, timestamp, sig)
    }
}
