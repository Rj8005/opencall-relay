package com.opencall.relay.vectors

import com.opencall.relay.offline.MeshCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * B4: conformance vectors for mesh payload encryption (docs/vectors/groupcrypto-v1.json) — fixed key and nonces, so
 * regenerating produces byte-identical output. An iOS/other implementation must reproduce every `blobHex`.
 */
class GroupCryptoVectorsTest {
    private fun hex(b: ByteArray) = VectorFiles.hex(b)

    @Test
    fun `generate groupcrypto vectors`() {
        val key = ByteArray(32) { (it * 3 + 1).toByte() }
        val src = 0x1122334455667788L
        val cases = listOf(
            Triple("CHAT broadcast", 4, MeshFrame_BROADCAST) to "hello mesh".toByteArray(),
            Triple("PHRASE unicast", 35, 0x0102030405060708L) to byteArrayOf(3, 0, 0, 0, 9),
            Triple("FRAME_TS (relay-renamed video; AAD uses canonical type 2)", 37, MeshFrame_BROADCAST) to ByteArray(24) { it.toByte() },
            Triple("empty payload", 5, 0x0102030405060708L) to ByteArray(0)
        )
        val out = ArrayList<Map<String, Any?>>()
        cases.forEachIndexed { i, (meta, pt) ->
            val (name, type, dst) = meta
            val nonce = ByteArray(12) { (i * 16 + it).toByte() }
            val aad = MeshCrypto.aad(3, src, dst, type)
            val blob = MeshCrypto.encrypt(key, aad, pt, nonce)
            assertArrayEquals(pt, MeshCrypto.decrypt(key, aad, blob))
            out.add(linkedMapOf(
                "name" to name, "type" to type, "srcId" to src.toString(), "dstId" to dst.toString(),
                "aadHex" to hex(aad), "nonceHex" to hex(nonce), "plaintextHex" to hex(pt), "blobHex" to hex(blob)
            ))
        }
        // rekey scenario
        val k1 = key; val k2 = ByteArray(32) { 0x55 }
        val g = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 1, k1)
        val inFlight = MeshCrypto.encrypt(k1, MeshCrypto.aad(3, src, MeshFrame_BROADCAST, 4), "in flight".toByteArray(), ByteArray(12) { 0x77 })
        g.rotate(2, k2, 1_000L)
        assertEquals("in flight", String(g.decrypt(MeshCrypto.aad(3, src, MeshFrame_BROADCAST, 4), inFlight, 1_000L + MeshCrypto.GroupKeys.PREVIOUS_GRACE_MS)!!))
        val root = linkedMapOf<String, Any?>(
            "schema" to "ocp-groupcrypto-vectors/1",
            "generatedBy" to "app/src/test/java/com/opencall/relay/vectors/GroupCryptoVectorsTest.kt",
            "algorithm" to "ChaCha20-Poly1305 (RFC 8439), 12-byte random nonce prefixed to the output, 16-byte tag appended",
            "aad" to "ver(1) || srcId(8 BE) || dstId(8 BE) || normalizedType(1); no ttl, no length; normalize 37->2 38->3 39->1 40->2",
            "plaintextTypes" to listOf(7, 44, 45, 46),
            "overheadBytes" to 28,
            "groupKeyHex" to hex(key),
            "vectors" to out,
            "rekey" to linkedMapOf(
                "graceMs" to MeshCrypto.GroupKeys.PREVIOUS_GRACE_MS, "maxPreviousEpochs" to MeshCrypto.GroupKeys.MAX_PREVIOUS_EPOCHS, "oldKeyHex" to hex(k1), "newKeyHex" to hex(k2), "epochFrom" to 1, "epochTo" to 2,
                "inFlightBlobHex" to hex(inFlight), "note" to "a frame encrypted under epoch 1 still opens until 10 minutes after the epoch 2 key is installed (the previous 3 epochs are kept, each for 10 minutes from the rekey that retired it)"
            )
        )
        VectorFiles.write("groupcrypto-v1.json", root)
    }

    private companion object { const val MeshFrame_BROADCAST = -1L }
}
