package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Test

/** A23: the media encrypt/decrypt path must cost <= 0.5 ms per ~7 KB frame (it measured 4.4-6.9 ms on the phone). */
class MeshCryptoBenchmarkTest {
    private val key = ByteArray(32) { (it * 7 + 1).toByte() }
    private val aad = MeshCrypto.aad(1, 11L, -1L, 2)
    private val frame = ByteArray(7_000) { (it * 31).toByte() }

    private fun avgMs(n: Int, block: () -> Unit): Double {
        repeat(300) { block() }                                      // warm-up (JIT, provider init)
        val t0 = System.nanoTime(); repeat(n) { block() }
        return (System.nanoTime() - t0) / 1e6 / n
    }

    @Test fun `platform path is wire-identical to bouncycastle in both directions`() {
        val nonces = MeshCrypto.NonceCounter()
        val viaFast = MeshCrypto.encryptFrame(key, aad, frame, nonces)
        assertArrayEquals(frame, MeshCrypto.decryptBc(key, aad, viaFast))                 // BC opens what the platform sealed
        val nonce = ByteArray(12) { 5 }
        val viaBc = MeshCrypto.encryptBc(key, aad, frame, nonce)
        assertArrayEquals(frame, MeshCrypto.decrypt(key, aad, viaBc))                      // platform opens what BC sealed
        val nonce2 = ByteArray(12) { 6 }                                                   // (the JDK refuses encrypt right after decrypt with the same nonce)
        assertArrayEquals(MeshCrypto.encryptBc(key, aad, frame, nonce2), FastAead.encrypt(key, aad, frame, nonce2))   // same bytes for the same nonce
        assertNull(MeshCrypto.decrypt(key, aad, viaFast.copyOf().also { it[30] = (it[30].toInt() xor 1).toByte() }))
        assertNull(MeshCrypto.decrypt(ByteArray(32), aad, viaFast))
    }

    @Test fun `counter nonces never repeat`() {
        val c = MeshCrypto.NonceCounter(); val seen = HashSet<String>()
        repeat(5_000) { assertTrue(seen.add(c.next().joinToString("") { b -> "%02x".format(b) })) }
    }

    private fun medianOf5(block: () -> Double): Double = List(5) { block() }.sorted()[2]

    /** B4: median of 5 timed runs, 2 ms bound (~10x the 0.15-0.3 ms normally measured, 10x under the phone's 4-7 ms): a noisy
     *  machine cannot fail it, an order-of-magnitude regression (e.g. a per-frame provider lookup or key schedule) still does. */
    @Test fun `per frame cost stays within 2 ms median of 5 runs`() {
        val nonces = MeshCrypto.NonceCounter()
        val fastEnc = medianOf5 { avgMs(500) { MeshCrypto.encryptFrame(key, aad, frame, nonces) } }
        val blob = MeshCrypto.encryptFrame(key, aad, frame, nonces)
        val fastDec = medianOf5 { avgMs(500) { MeshCrypto.decrypt(key, aad, blob) } }
        val bcEnc = medianOf5 { avgMs(300) { MeshCrypto.encryptBc(key, aad, frame, ByteArray(12) { 9 }) } }
        println("CRYPTO-BENCH 7000B frame (JVM, median of 5): bc enc=%.3f ms | platform enc=%.3f ms dec=%.3f ms".format(bcEnc, fastEnc, fastDec))
        assertTrue("encrypt ${fastEnc}ms", fastEnc <= 2.0)
        assertTrue("decrypt ${fastDec}ms", fastDec <= 2.0)
    }
}
