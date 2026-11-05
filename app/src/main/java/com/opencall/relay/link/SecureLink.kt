package com.opencall.relay.link

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The local mesh identity as the secure link needs it: who we are and how to sign. No private key leaves its owner. */
interface SecureLinkIdentity {
    /** 64-bit node id, = big-endian first 8 bytes of SHA-256([edPub]). */
    val nodeId: Long

    /** Raw 32-byte Ed25519 public key. */
    val edPub: ByteArray

    /** Pure Ed25519 (RFC 8032) signature, 64 bytes, over exactly [bytes]. */
    fun sign(bytes: ByteArray): ByteArray
}

/** Any handshake or record failure. The link must be considered dead afterwards. */
class SecureLinkException(message: String) : IOException(message)

/**
 * OCP BLE link v1 security: a mutually authenticated X25519 handshake signed with the peers' Ed25519 mesh
 * identities, then ChaCha20-Poly1305 records over any InputStream/OutputStream pair. Pure Kotlin on top of
 * BouncyCastle's lightweight API; byte layouts are specified in docs/ocp-ble-link-v1.md.
 *
 * The initiator is the phone that dialed. After [initiate] or [respond] returns, [input] and [output]
 * carry plaintext to the caller and encrypted records to the wire.
 */
class SecureLink private constructor(
    private val rawIn: InputStream,
    private val rawOut: OutputStream,
    val remoteNodeId: Long,
    val remoteEdPub: ByteArray,
    sendKey: ByteArray,
    recvKey: ByteArray,
    /** Transcript values, exposed for test vectors and diagnostics (never secret key material). */
    val transcriptHash: ByteArray
) : Closeable {

    val output: DataOutputStream = DataOutputStream(RecordOutputStream(rawOut, sendKey))
    val input: DataInputStream = DataInputStream(RecordInputStream(rawIn, recvKey))

    override fun close() {
        try { rawOut.close() } catch (_: Exception) {}
        try { rawIn.close() } catch (_: Exception) {}
    }

    /** Test/diagnostic access to the derived keys; the initiator sends with the first. */
    class DerivedKeys(val initiatorToResponder: ByteArray, val responderToInitiator: ByteArray)

    companion object {
        const val VERSION: Int = 1
        const val HANDSHAKE_TIMEOUT_MS = 5_000L
        const val MAX_PLAINTEXT = 4096
        const val TAG_BYTES = 16
        const val HS_LENGTH = 4 + 1 + 32 + 8 + 32 + 64 // 141
        const val HS3_LENGTH = 64

        private val MAGIC = "OCPB".toByteArray(Charsets.US_ASCII)
        private val LABEL_HS1 = "OCP-BLE-HS1".toByteArray(Charsets.US_ASCII)
        private val LABEL_HS2 = "OCP-BLE-HS2".toByteArray(Charsets.US_ASCII)
        private val LABEL_HS3 = "OCP-BLE-HS3".toByteArray(Charsets.US_ASCII)
        private val HKDF_INFO = "OCP-BLE-LINK-v1 keys".toByteArray(Charsets.US_ASCII)
        private val RECORD_AAD = "OCPB1".toByteArray(Charsets.US_ASCII)

        /**
         * Runs the initiator side. [abort] is called from a timer thread if the handshake exceeds [timeoutMs]
         * (it should close the underlying socket, which unblocks the pending read); null means no timeout.
         * [ephemeralSeed] (32 bytes) exists so tests can fix the ephemeral key; production passes null.
         */
        fun initiate(
            rawIn: InputStream,
            rawOut: OutputStream,
            identity: SecureLinkIdentity,
            abort: (() -> Unit)? = null,
            timeoutMs: Long = HANDSHAKE_TIMEOUT_MS,
            ephemeralSeed: ByteArray? = null
        ): SecureLink = withDeadline(abort, timeoutMs) {
            val ephPriv = X25519PrivateKeyParameters(ephemeralSeed ?: randomBytes(32), 0)
            val ephI = ephPriv.generatePublicKey().encoded
            val nodeIdI = nodeIdBytes(identity.nodeId)

            val sigI = identity.sign(digest(LABEL_HS1, byteArrayOf(VERSION.toByte()), ephI, nodeIdI))
            val hs1 = concat(MAGIC, byteArrayOf(VERSION.toByte()), ephI, nodeIdI, identity.edPub, sigI)
            rawOut.write(hs1)
            rawOut.flush()

            val hs2 = readExact(rawIn, HS_LENGTH)
            val parsed = parseHello(hs2, "HS2")
            val ephR = parsed.eph
            val nodeIdR = nodeIdBytes(parsed.nodeId)
            val sigDigest = digest(LABEL_HS2, ephI, ephR, nodeIdR, nodeIdI)
            if (!verifyEd25519(parsed.edPub, sigDigest, parsed.sig)) throw SecureLinkException("HS2 signature invalid")

            val sigI2 = identity.sign(digest(LABEL_HS3, ephI, ephR, nodeIdI, nodeIdR))
            rawOut.write(sigI2)
            rawOut.flush()

            val keys = deriveKeys(agree(ephPriv, ephR), hs1, hs2)
            SecureLink(rawIn, rawOut, parsed.nodeId, parsed.edPub, keys.initiatorToResponder, keys.responderToInitiator, transcriptHash(hs1, hs2))
        }

        /** Runs the responder side; same parameters as [initiate]. */
        fun respond(
            rawIn: InputStream,
            rawOut: OutputStream,
            identity: SecureLinkIdentity,
            abort: (() -> Unit)? = null,
            timeoutMs: Long = HANDSHAKE_TIMEOUT_MS,
            ephemeralSeed: ByteArray? = null
        ): SecureLink = withDeadline(abort, timeoutMs) {
            val hs1 = readExact(rawIn, HS_LENGTH)
            val parsed = parseHello(hs1, "HS1")
            val ephI = parsed.eph
            val nodeIdI = nodeIdBytes(parsed.nodeId)
            val sigDigest = digest(LABEL_HS1, byteArrayOf(VERSION.toByte()), ephI, nodeIdI)
            if (!verifyEd25519(parsed.edPub, sigDigest, parsed.sig)) throw SecureLinkException("HS1 signature invalid")

            val ephPriv = X25519PrivateKeyParameters(ephemeralSeed ?: randomBytes(32), 0)
            val ephR = ephPriv.generatePublicKey().encoded
            val nodeIdR = nodeIdBytes(identity.nodeId)
            val sigR = identity.sign(digest(LABEL_HS2, ephI, ephR, nodeIdR, nodeIdI))
            val hs2 = concat(MAGIC, byteArrayOf(VERSION.toByte()), ephR, nodeIdR, identity.edPub, sigR)
            rawOut.write(hs2)
            rawOut.flush()

            val sigI2 = readExact(rawIn, HS3_LENGTH)
            if (!verifyEd25519(parsed.edPub, digest(LABEL_HS3, ephI, ephR, nodeIdI, nodeIdR), sigI2)) {
                throw SecureLinkException("HS3 signature invalid")
            }

            val keys = deriveKeys(agree(ephPriv, ephI), hs1, hs2)
            SecureLink(rawIn, rawOut, parsed.nodeId, parsed.edPub, keys.responderToInitiator, keys.initiatorToResponder, transcriptHash(hs1, hs2))
        }

        /** shared secret -> (k_i2r, k_r2i). th = SHA-256(HS1 | HS2); okm = HKDF-SHA256(shared, salt=th, info, 64). */
        fun deriveKeys(shared: ByteArray, hs1: ByteArray, hs2: ByteArray): DerivedKeys {
            val th = transcriptHash(hs1, hs2)
            val hkdf = HKDFBytesGenerator(SHA256Digest())
            hkdf.init(HKDFParameters(shared, th, HKDF_INFO))
            val okm = ByteArray(64)
            hkdf.generateBytes(okm, 0, okm.size)
            return DerivedKeys(okm.copyOfRange(0, 32), okm.copyOfRange(32, 64))
        }

        fun transcriptHash(hs1: ByteArray, hs2: ByteArray): ByteArray = sha256(concat(hs1, hs2))

        /** The 12-byte record nonce: 4 zero bytes | 8-byte big-endian counter. */
        fun recordNonce(counter: Long): ByteArray {
            val n = ByteArray(12)
            ByteBuffer.wrap(n, 4, 8).putLong(counter)
            return n
        }

        // ── parsing / primitives ────────────────────────────────────────────

        private class Hello(val eph: ByteArray, val nodeId: Long, val edPub: ByteArray, val sig: ByteArray)

        private fun parseHello(bytes: ByteArray, which: String): Hello {
            if (bytes.size != HS_LENGTH) throw SecureLinkException("$which wrong length ${bytes.size}")
            val buf = ByteBuffer.wrap(bytes)
            val magic = ByteArray(4).also { buf.get(it) }
            if (!magic.contentEquals(MAGIC)) throw SecureLinkException("$which bad magic")
            val ver = buf.get().toInt() and 0xFF
            if (ver != VERSION) throw SecureLinkException("$which unsupported version $ver")
            val eph = ByteArray(32).also { buf.get(it) }
            val nodeId = buf.long
            val edPub = ByteArray(32).also { buf.get(it) }
            val sig = ByteArray(64).also { buf.get(it) }
            if (deriveNodeId(edPub) != nodeId) throw SecureLinkException("$which nodeId does not match public key")
            return Hello(eph, nodeId, edPub, sig)
        }

        /** Same derivation as MeshSigner.deriveNodeId: SHA-256(pubkey)[0..8] as a big-endian Long. */
        fun deriveNodeId(edPub: ByteArray): Long = ByteBuffer.wrap(sha256(edPub), 0, 8).long

        private fun agree(priv: X25519PrivateKeyParameters, peerPublic: ByteArray): ByteArray {
            val agreement = X25519Agreement()
            agreement.init(priv)
            val out = ByteArray(32)
            try {
                agreement.calculateAgreement(X25519PublicKeyParameters(peerPublic, 0), out, 0)
            } catch (e: RuntimeException) {
                throw SecureLinkException("key agreement failed")
            }
            return out
        }

        private fun verifyEd25519(pub: ByteArray, message: ByteArray, sig: ByteArray): Boolean = try {
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(pub, 0))
            verifier.update(message, 0, message.size)
            verifier.verifySignature(sig)
        } catch (e: Exception) {
            false
        }

        private fun nodeIdBytes(id: Long): ByteArray = ByteBuffer.allocate(8).putLong(id).array()

        private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun digest(vararg parts: ByteArray): ByteArray = sha256(concat(*parts))

        private fun concat(vararg parts: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            parts.forEach { out.write(it) }
            return out.toByteArray()
        }

        private fun readExact(input: InputStream, n: Int): ByteArray {
            val out = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(out, off, n - off)
                if (r < 0) throw SecureLinkException("link closed during handshake")
                off += r
            }
            return out
        }

        /** Runs [block]; if it hasn't finished by [timeoutMs], calls [abort] (to unblock a pending read) and fails with a timeout. */
        private fun <T> withDeadline(abort: (() -> Unit)?, timeoutMs: Long, block: () -> T): T {
            val timedOut = AtomicBoolean(false)
            val scheduler = if (abort != null) {
                Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "OcpbHandshakeTimeout").apply { isDaemon = true } }
            } else null
            scheduler?.schedule(Runnable {
                timedOut.set(true)
                try { abort?.invoke() } catch (_: Exception) {}
            }, timeoutMs, TimeUnit.MILLISECONDS)
            try {
                return block()
            } catch (e: IOException) {
                if (timedOut.get()) throw SecureLinkException("handshake timeout")
                throw e
            } finally {
                scheduler?.shutdownNow()
            }
        }
    }

    // ── record layer ────────────────────────────────────────────────────────

    /** Encrypts every write into one or more records `[2B BE ctLen][ciphertext + 16B tag]`, at most [MAX_PLAINTEXT] bytes each. */
    private class RecordOutputStream(private val out: OutputStream, private val key: ByteArray) : OutputStream() {
        private val cipher = ChaCha20Poly1305()
        private var counter = 0L
        private var dead = false

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            var pos = off
            val end = off + len
            while (pos < end) {
                val n = minOf(MAX_PLAINTEXT, end - pos)
                writeRecord(b, pos, n)
                pos += n
            }
        }

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun flush() {
            out.flush()
        }

        override fun close() {
            out.close()
        }

        private fun writeRecord(pt: ByteArray, off: Int, len: Int) {
            if (dead) throw SecureLinkException("link is closed")
            if (counter < 0) { // 2^63 records: treat as overflow
                dead = true
                throw SecureLinkException("send counter overflow")
            }
            cipher.init(true, AEADParameters(KeyParameter(key), TAG_BYTES * 8, recordNonce(counter), RECORD_AAD))
            val ct = ByteArray(cipher.getOutputSize(len))
            var n = cipher.processBytes(pt, off, len, ct, 0)
            n += cipher.doFinal(ct, n)
            counter++
            val record = ByteBuffer.allocate(2 + n).putShort(n.toShort()).put(ct, 0, n).array()
            out.write(record)
        }
    }

    /** Reads and decrypts records; a bad tag, bad length or counter overflow throws and kills the stream. */
    private class RecordInputStream(private val inp: InputStream, private val key: ByteArray) : InputStream() {
        private val cipher = ChaCha20Poly1305()
        private var counter = 0L
        private var buffer = ByteArray(0)
        private var pos = 0
        private var dead = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= buffer.size && !fill()) return -1
            val n = minOf(len, buffer.size - pos)
            System.arraycopy(buffer, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = buffer.size - pos

        override fun close() {
            inp.close()
        }

        /** Loads the next record into [buffer]; false on a clean end of stream between records. */
        private fun fill(): Boolean {
            if (dead) throw SecureLinkException("link is closed")
            val lenBytes = ByteArray(2)
            var got = 0
            while (got < 2) {
                val r = inp.read(lenBytes, got, 2 - got)
                if (r < 0) {
                    if (got == 0) return false
                    throw SecureLinkException("truncated record header")
                }
                got += r
            }
            val ctLen = ((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)
            if (ctLen < TAG_BYTES + 1 || ctLen > MAX_PLAINTEXT + TAG_BYTES) {
                dead = true
                throw SecureLinkException("bad record length $ctLen")
            }
            val ct = ByteArray(ctLen)
            var read = 0
            while (read < ctLen) {
                val r = inp.read(ct, read, ctLen - read)
                if (r < 0) throw SecureLinkException("truncated record")
                read += r
            }
            if (counter < 0) {
                dead = true
                throw SecureLinkException("receive counter overflow")
            }
            try {
                cipher.init(false, AEADParameters(KeyParameter(key), TAG_BYTES * 8, recordNonce(counter), RECORD_AAD))
                val pt = ByteArray(cipher.getOutputSize(ctLen))
                var n = cipher.processBytes(ct, 0, ctLen, pt, 0)
                n += cipher.doFinal(pt, n)
                counter++
                buffer = pt.copyOf(n)
                pos = 0
            } catch (e: Exception) {
                dead = true
                throw SecureLinkException("record authentication failed")
            }
            return true
        }
    }
}
