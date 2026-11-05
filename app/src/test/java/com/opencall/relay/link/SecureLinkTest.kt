package com.opencall.relay.link

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import com.opencall.relay.vectors.VectorFiles
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Deterministic tests for [SecureLink]: identity and ephemeral seeds are fixed, so every handshake and record
 * byte is reproducible. Each vector is also printed as hex (see [dump]) so the numbers can be captured and
 * pasted into docs/ocp-ble-link-v1.md or a Swift test as golden values. The expected values asserted here are
 * recomputed independently from the written spec (docs/ocp-ble-link-v1.md), not read back from SecureLink.
 */
class SecureLinkTest {

    // ── fixtures ────────────────────────────────────────────────────────────

    private val identitySeedI = ByteArray(32) { (it + 1).toByte() }
    private val identitySeedR = ByteArray(32) { (0x80 + it).toByte() }
    private val ephSeedI = ByteArray(32) { (0x40 + it).toByte() }
    private val ephSeedR = ByteArray(32) { (0xC0 + it).toByte() }

    private open class SeedIdentity(seed: ByteArray) : SecureLinkIdentity {
        private val priv = Ed25519PrivateKeyParameters(seed, 0)
        override val edPub: ByteArray = priv.generatePublicKey().encoded
        override val nodeId: Long = SecureLink.deriveNodeId(edPub)
        override fun sign(bytes: ByteArray): ByteArray {
            val signer = Ed25519Signer()
            signer.init(true, priv)
            signer.update(bytes, 0, bytes.size)
            return signer.generateSignature()
        }
    }

    /** Claims a node id that doesn't match its own public key. */
    private class LyingIdentity(seed: ByteArray) : SeedIdentity(seed) {
        override val nodeId: Long = super.nodeId xor 1L
    }

    private val eof = ByteArray(0)

    /** One direction of an in-memory duplex: bytes written to [output] are read from [input]. */
    private inner class Pipe {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private var current = ByteArray(0)
        private var pos = 0

        val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                queue.put(byteArrayOf(b.toByte()))
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len > 0) queue.put(b.copyOfRange(off, off + len))
            }

            override fun close() {
                queue.put(eof)
            }
        }

        val input: InputStream = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (pos >= current.size) {
                    val next = queue.poll(5, TimeUnit.SECONDS) ?: throw IOException("test pipe timeout")
                    if (next === eof) {
                        queue.put(eof)
                        return -1
                    }
                    current = next
                    pos = 0
                }
                val n = minOf(len, current.size - pos)
                System.arraycopy(current, pos, b, off, n)
                pos += n
                return n
            }
        }
    }

    /** Copies everything written to [sink] and optionally flips one bit at absolute byte [flipAt]. */
    private class Tee(private val target: OutputStream, val sink: ByteArrayOutputStream, private val flipAt: Int = -1) : OutputStream() {
        private var total = 0
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            val copy = b.copyOfRange(off, off + len)
            if (flipAt >= total && flipAt < total + len) copy[flipAt - total] = (copy[flipAt - total].toInt() xor 0x01).toByte()
            sink.write(copy)
            target.write(copy)
            total += len
        }
        override fun close() = target.close()
    }

    private class Run(
        val initiator: SecureLink?, val responder: SecureLink?,
        val initiatorError: Throwable?, val responderError: Throwable?,
        val i2r: ByteArrayOutputStream, val r2i: ByteArrayOutputStream
    )

    private fun handshake(
        initiatorIdentity: SecureLinkIdentity = SeedIdentity(identitySeedI),
        responderIdentity: SecureLinkIdentity = SeedIdentity(identitySeedR),
        flipI2rAt: Int = -1
    ): Run {
        val i2rPipe = Pipe()
        val r2iPipe = Pipe()
        val i2r = ByteArrayOutputStream()
        val r2i = ByteArrayOutputStream()
        val iOut = Tee(i2rPipe.output, i2r, flipI2rAt)
        val rOut = Tee(r2iPipe.output, r2i)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fi = pool.submit(Callable<SecureLink> {
                try {
                    SecureLink.initiate(r2iPipe.input, iOut, initiatorIdentity, ephemeralSeed = ephSeedI)
                } catch (e: Throwable) {
                    iOut.close()
                    throw e
                }
            })
            val fr = pool.submit(Callable<SecureLink> {
                try {
                    SecureLink.respond(i2rPipe.input, rOut, responderIdentity, ephemeralSeed = ephSeedR)
                } catch (e: Throwable) {
                    rOut.close()
                    throw e
                }
            })
            fun <T> result(f: java.util.concurrent.Future<T>): Pair<T?, Throwable?> = try {
                f.get(10, TimeUnit.SECONDS) to null
            } catch (e: ExecutionException) {
                null to e.cause
            }
            val (i, ie) = result(fi)
            val (r, re) = result(fr)
            return Run(i, r, ie, re, i2r, r2i)
        } finally {
            pool.shutdownNow()
        }
    }

    // ── independent reference (written from the spec text) ──────────────────

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun be8(v: Long) = ByteBuffer.allocate(8).putLong(v).array()

    private fun verify(pub: ByteArray, msg: ByteArray, sig: ByteArray): Boolean {
        val v = Ed25519Signer()
        v.init(false, Ed25519PublicKeyParameters(pub, 0))
        v.update(msg, 0, msg.size)
        return v.verifySignature(sig)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun dump(label: String, b: ByteArray) = println("VECTOR $label (${b.size}B) = ${hex(b)}")

    private fun chachaOpen(key: ByteArray, counter: Long, record: ByteArray): ByteArray {
        val nonce = ByteArray(12)
        ByteBuffer.wrap(nonce, 4, 8).putLong(counter)
        val c = ChaCha20Poly1305()
        c.init(false, AEADParameters(KeyParameter(key), 128, nonce, ascii("OCPB1")))
        val ct = record.copyOfRange(2, record.size)
        val out = ByteArray(c.getOutputSize(ct.size))
        var n = c.processBytes(ct, 0, ct.size, out, 0)
        n += c.doFinal(out, n)
        return out.copyOf(n)
    }

    // ── tests ───────────────────────────────────────────────────────────────

    @Test
    fun `handshake bytes follow the spec and both sides derive the same link`() {
        val idI = SeedIdentity(identitySeedI)
        val idR = SeedIdentity(identitySeedR)
        val run = handshake()
        assertEquals(null, run.initiatorError)
        assertEquals(null, run.responderError)
        val initiator = run.initiator!!
        val responder = run.responder!!

        val wireI2r = run.i2r.toByteArray()
        val hs1 = wireI2r.copyOfRange(0, SecureLink.HS_LENGTH)
        val hs3 = wireI2r.copyOfRange(SecureLink.HS_LENGTH, SecureLink.HS_LENGTH + SecureLink.HS3_LENGTH)
        val hs2 = run.r2i.toByteArray()
        assertEquals(141, hs1.size)
        assertEquals(141, hs2.size)
        assertEquals(64, hs3.size)

        // Layout: "OCPB" | ver | eph | nodeId | edPub | sig
        assertArrayEquals(ascii("OCPB"), hs1.copyOfRange(0, 4))
        assertEquals(1, hs1[4].toInt())
        val ephI = X25519PrivateKeyParameters(ephSeedI, 0).generatePublicKey().encoded
        val ephR = X25519PrivateKeyParameters(ephSeedR, 0).generatePublicKey().encoded
        assertArrayEquals(ephI, hs1.copyOfRange(5, 37))
        assertArrayEquals(be8(idI.nodeId), hs1.copyOfRange(37, 45))
        assertArrayEquals(idI.edPub, hs1.copyOfRange(45, 77))
        assertArrayEquals(ephR, hs2.copyOfRange(5, 37))
        assertArrayEquals(be8(idR.nodeId), hs2.copyOfRange(37, 45))
        assertArrayEquals(idR.edPub, hs2.copyOfRange(45, 77))

        // nodeId == SHA-256(edPub)[0..8]
        assertArrayEquals(sha256(idI.edPub).copyOf(8), be8(idI.nodeId))
        assertArrayEquals(sha256(idR.edPub).copyOf(8), be8(idR.nodeId))

        // Signatures over the spec's digests
        val digest1 = sha256(ascii("OCP-BLE-HS1"), byteArrayOf(1), ephI, be8(idI.nodeId))
        val digest2 = sha256(ascii("OCP-BLE-HS2"), ephI, ephR, be8(idR.nodeId), be8(idI.nodeId))
        val digest3 = sha256(ascii("OCP-BLE-HS3"), ephI, ephR, be8(idI.nodeId), be8(idR.nodeId))
        assertTrue(verify(idI.edPub, digest1, hs1.copyOfRange(77, 141)))
        assertTrue(verify(idR.edPub, digest2, hs2.copyOfRange(77, 141)))
        assertTrue(verify(idI.edPub, digest3, hs3))

        // Both ends know each other
        assertEquals(idR.nodeId, initiator.remoteNodeId)
        assertEquals(idI.nodeId, responder.remoteNodeId)
        assertArrayEquals(idR.edPub, initiator.remoteEdPub)
        assertArrayEquals(idI.edPub, responder.remoteEdPub)

        // Key schedule, recomputed: th = SHA-256(HS1|HS2); okm = HKDF-SHA256(shared, th, info, 64)
        val th = sha256(hs1, hs2)
        assertArrayEquals(th, initiator.transcriptHash)
        assertArrayEquals(th, responder.transcriptHash)
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(ephSeedI, 0))
        val shared = ByteArray(32)
        agreement.calculateAgreement(X25519PublicKeyParameters(ephR, 0), shared, 0)
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(shared, th, ascii("OCP-BLE-LINK-v1 keys")))
        val okm = ByteArray(64)
        hkdf.generateBytes(okm, 0, 64)
        val kI2r = okm.copyOfRange(0, 32)
        val kR2i = okm.copyOfRange(32, 64)
        val derived = SecureLink.deriveKeys(shared, hs1, hs2)
        assertArrayEquals(kI2r, derived.initiatorToResponder)
        assertArrayEquals(kR2i, derived.responderToInitiator)

        // First two encrypted records initiator -> responder
        val msg1 = "hello".toByteArray(Charsets.US_ASCII)
        val msg2 = ByteArray(32) { it.toByte() }
        val before = run.i2r.size()
        initiator.output.write(msg1)
        initiator.output.flush()
        initiator.output.write(msg2)
        initiator.output.flush()
        val records = run.i2r.toByteArray().copyOfRange(before, run.i2r.size())
        val rec1 = records.copyOfRange(0, 2 + msg1.size + 16)
        val rec2 = records.copyOfRange(rec1.size, records.size)
        assertEquals(msg1.size + 16, ((rec1[0].toInt() and 0xFF) shl 8) or (rec1[1].toInt() and 0xFF))
        assertEquals(msg2.size + 16, ((rec2[0].toInt() and 0xFF) shl 8) or (rec2[1].toInt() and 0xFF))
        assertArrayEquals(msg1, chachaOpen(kI2r, 0, rec1))
        assertArrayEquals(msg2, chachaOpen(kI2r, 1, rec2))

        // The responder's SecureLink reads the same plaintext back
        val got1 = ByteArray(msg1.size)
        responder.input.readFully(got1)
        val got2 = ByteArray(msg2.size)
        responder.input.readFully(got2)
        assertArrayEquals(msg1, got1)
        assertArrayEquals(msg2, got2)

        // And the reverse direction uses the other key
        val before2 = run.r2i.size()
        responder.output.write(msg1)
        responder.output.flush()
        val back = run.r2i.toByteArray().copyOfRange(before2, run.r2i.size())
        assertArrayEquals(msg1, chachaOpen(kR2i, 0, back))

        dump("HS1", hs1)
        dump("HS2", hs2)
        dump("HS3", hs3)
        dump("th", th)
        dump("shared", shared)
        dump("k_i2r", kI2r)
        dump("k_r2i", kR2i)
        dump("record0 (plaintext 'hello')", rec1)
        dump("record1 (plaintext 00..1f)", rec2)

        VectorFiles.write("securelink-v1.json", linkedMapOf<String, Any?>(
            "schema" to "ocp-securelink-vectors/1",
            "generatedBy" to "app/src/test/java/com/opencall/relay/link/SecureLinkTest.kt",
            "spec" to "docs/ocp-ble-link-v1.md",
            "initiator" to linkedMapOf(
                "identitySeedHex" to hex(identitySeedI), "ephemeralSeedHex" to hex(ephSeedI),
                "edPubHex" to hex(idI.edPub), "nodeIdHex" to String.format("%016x", idI.nodeId), "ephemeralPubHex" to hex(ephI)
            ),
            "responder" to linkedMapOf(
                "identitySeedHex" to hex(identitySeedR), "ephemeralSeedHex" to hex(ephSeedR),
                "edPubHex" to hex(idR.edPub), "nodeIdHex" to String.format("%016x", idR.nodeId), "ephemeralPubHex" to hex(ephR)
            ),
            "hs1Hex" to hex(hs1), "hs2Hex" to hex(hs2), "hs3Hex" to hex(hs3),
            "transcriptHashHex" to hex(th), "sharedSecretHex" to hex(shared),
            "keyInitiatorToResponderHex" to hex(kI2r), "keyResponderToInitiatorHex" to hex(kR2i),
            "records" to listOf(
                linkedMapOf("direction" to "initiator->responder", "counter" to 0, "plaintextHex" to hex(msg1), "recordHex" to hex(rec1)),
                linkedMapOf("direction" to "initiator->responder", "counter" to 1, "plaintextHex" to hex(msg2), "recordHex" to hex(rec2)),
                linkedMapOf("direction" to "responder->initiator", "counter" to 0, "plaintextHex" to hex(msg1), "recordHex" to hex(back))
            )
        ))
    }

    @Test
    fun `handshake and records are fully deterministic for fixed seeds`() {
        val a = handshake()
        val b = handshake()
        assertArrayEquals(a.i2r.toByteArray(), b.i2r.toByteArray())
        assertArrayEquals(a.r2i.toByteArray(), b.r2i.toByteArray())
    }

    @Test
    fun `the same plaintext sent twice gives different records because the counter advances`() {
        val run = handshake()
        val link = run.initiator!!
        val start = run.i2r.size()
        link.output.write(byteArrayOf(1, 2, 3))
        val first = run.i2r.toByteArray().copyOfRange(start, run.i2r.size())
        val mid = run.i2r.size()
        link.output.write(byteArrayOf(1, 2, 3))
        val second = run.i2r.toByteArray().copyOfRange(mid, run.i2r.size())
        assertEquals(first.size, second.size)
        assertFalse(first.contentEquals(second))
    }

    @Test
    fun `a flipped ciphertext bit is rejected and kills the link`() {
        // HS1 (141) + HS3 (64) = 205 bytes precede the first record; flip a bit inside its ciphertext.
        val run = handshake(flipI2rAt = 205 + 2 + 1)
        val initiator = run.initiator!!
        val responder = run.responder!!
        initiator.output.write("tamper-me".toByteArray())
        initiator.output.flush()
        try {
            responder.input.readFully(ByteArray(9))
            fail("tampered record must not decrypt")
        } catch (e: IOException) {
            assertTrue(e is SecureLinkException)
        }
        try {
            responder.input.read()
            fail("link must stay dead after an authentication failure")
        } catch (e: IOException) {
            // expected
        }
    }

    @Test
    fun `a node id that does not match the public key aborts the handshake`() {
        val run = handshake(initiatorIdentity = LyingIdentity(identitySeedI))
        assertTrue(run.responderError is SecureLinkException)
        assertTrue("responder must name the nodeId mismatch", run.responderError!!.message!!.contains("nodeId"))
        assertTrue(run.initiatorError != null)
    }

    @Test
    fun `a corrupted HS1 signature aborts the handshake`() {
        // Byte 100 of HS1 sits inside sigI (bytes 77..140).
        val run = handshake(flipI2rAt = 100)
        assertTrue(run.responderError is SecureLinkException)
        assertTrue(run.responderError!!.message!!.contains("signature"))
        assertTrue(run.initiator == null || run.initiatorError != null)
    }
}
