package com.opencall.relay.offline

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * B4 / A4.2: mesh payload encryption — pure (no Android), unit-tested, with conformance vectors in
 * docs/vectors/groupcrypto-v1.json.
 *
 *   encrypted payload = nonce(12 random) || ChaCha20-Poly1305(groupKey[epoch], plaintext)   (ciphertext || 16-byte tag)
 *   AAD = ver(1) || srcId(8) || dstId(8) || normalizedType(1)
 *
 * The AAD is the frame header MINUS the fields a relay legitimately rewrites: `ttl` (decremented per hop) and `length`;
 * and the type is normalised (37->2, 38->3, 39->1, 40->2) because relays rename media frames per link. Encrypt first,
 * then sign the ciphertext (MeshSigner), so a relay can verify a frame without being able to read it. HELLO,
 * GROUP_KEY, GW_ANNOUNCE and TWIN_LINK stay plaintext.
 */
object MeshCrypto {
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    const val OVERHEAD = NONCE_BYTES + TAG_BYTES
    const val KEY_BYTES = 32

    /** Frame types that are NOT encrypted: HELLO(7), GROUP_KEY(44), GW_ANNOUNCE(45), TWIN_LINK(46). */
    private val PLAINTEXT_TYPES: Set<Int> = setOf(7, 44, 45, 46)
    private val MEDIA_TYPES: Set<Int> = setOf(1, 2, 3, 37, 38, 39, 40)

    /** B4: media (video/audio) is encrypted too. Flip to false to leave 1,2,3,37-40 in the clear. */
    const val ENCRYPT_MEDIA = true

    fun isEncryptedType(type: Int): Boolean = when {
        type in PLAINTEXT_TYPES -> false
        type in MEDIA_TYPES -> ENCRYPT_MEDIA
        else -> true
    }

    /** Relays rename media frames per link; both ends bind the AAD to the canonical type. */
    fun normalizeType(type: Int): Int = when (type) { 37 -> 2; 38 -> 3; 39 -> 1; 40 -> 2; else -> type }

    fun aad(ver: Int, srcId: Long, dstId: Long, type: Int): ByteArray =
        ByteBuffer.allocate(1 + 8 + 8 + 1).put(ver.toByte()).putLong(srcId).putLong(dstId).put(normalizeType(type).toByte()).array()

    fun encrypt(key: ByteArray, aad: ByteArray, plaintext: ByteArray, random: SecureRandom = SecureRandom()): ByteArray =
        encrypt(key, aad, plaintext, ByteArray(NONCE_BYTES).also { random.nextBytes(it) })

    /** A23: the per-frame path. Same wire format (nonce || ciphertext || tag, RFC 8439) as [encrypt]; differs only in HOW it is
     *  computed: the platform's native ChaCha20-Poly1305 (Conscrypt/JCE) on a cached per-thread Cipher, a counter nonce
     *  ([NonceCounter]: no SecureRandom call per frame), and ONE output allocation. Falls back to the BouncyCastle path. */
    fun encryptFrame(key: ByteArray, aad: ByteArray, plaintext: ByteArray, nonces: NonceCounter): ByteArray {
        val nonce = nonces.next()
        return FastAead.encrypt(key, aad, plaintext, nonce) ?: encrypt(key, aad, plaintext, nonce)
    }

    /** A23: unique 12-byte nonces without a per-frame RNG call: a random 96-bit start, then +1 per frame. */
    class NonceCounter(random: SecureRandom = SecureRandom()) {
        private val n = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        @Synchronized fun next(): ByteArray {
            var i = NONCE_BYTES - 1
            while (i >= 0) { n[i]++; if (n[i] != 0.toByte()) break; i-- }
            return n.copyOf()
        }
    }

    /** The BouncyCastle implementation, kept as the reference and fallback ([encryptFrame]/[decrypt] try the platform first). */
    fun encryptBc(key: ByteArray, aad: ByteArray, plaintext: ByteArray, nonce: ByteArray): ByteArray = encrypt(key, aad, plaintext, nonce)

    fun encrypt(key: ByteArray, aad: ByteArray, plaintext: ByteArray, nonce: ByteArray): ByteArray {
        require(key.size == KEY_BYTES && nonce.size == NONCE_BYTES)
        val c = ChaCha20Poly1305()
        c.init(true, AEADParameters(KeyParameter(key), TAG_BYTES * 8, nonce, aad))
        val out = ByteArray(c.getOutputSize(plaintext.size))
        val n = c.processBytes(plaintext, 0, plaintext.size, out, 0)
        c.doFinal(out, n)
        return nonce + out
    }

    /** Null when the blob is too short or the tag does not verify (wrong key/epoch, tampered, wrong header). */
    fun decrypt(key: ByteArray, aad: ByteArray, blob: ByteArray): ByteArray? {
        if (blob.size < OVERHEAD || key.size != KEY_BYTES) return null
        when (val r = FastAead.decrypt(key, aad, blob)) {
            is FastAead.Result.Plain -> return r.bytes
            FastAead.Result.BadTag -> return null
            FastAead.Result.Unavailable -> Unit
        }
        return decryptBc(key, aad, blob)
    }

    fun decryptBc(key: ByteArray, aad: ByteArray, blob: ByteArray): ByteArray? {
        if (blob.size < OVERHEAD || key.size != KEY_BYTES) return null
        return try {
            val c = ChaCha20Poly1305()
            c.init(false, AEADParameters(KeyParameter(key), TAG_BYTES * 8, blob.copyOfRange(0, NONCE_BYTES), aad))
            val ct = blob.copyOfRange(NONCE_BYTES, blob.size)
            val out = ByteArray(c.getOutputSize(ct.size))
            val n = c.processBytes(ct, 0, ct.size, out, 0)
            c.doFinal(out, n)
            out
        } catch (_: Exception) { null }
    }

    // ── group key state ──────────────────────────────────────────────────────
    /** One group's key material: the current epoch plus up to [MAX_PREVIOUS_EPOCHS] retired epochs, each kept for
     *  [PREVIOUS_GRACE_MS] after the rekey that retired it (so carried store-and-forward frames sent before a rekey
     *  still open). Encryption always uses the current epoch only. */
    class GroupKeys(val groupId: String, val adminNodeId: Long, epoch: Int, key: ByteArray) {
        /** A retired epoch's key, usable for decrypting until [untilMs] (epoch ms). */
        class Retired(val epoch: Int, val key: ByteArray, val untilMs: Long)

        @Volatile var epoch: Int = epoch; private set
        @Volatile private var key: ByteArray = key
        @Volatile private var retired: List<Retired> = emptyList()      // newest first

        fun currentKey(): ByteArray = key

        /** Retired epochs still in their window at [nowMs], newest first (what the vault persists). */
        fun retiredSnapshot(nowMs: Long): List<Retired> = retired.filter { nowMs <= it.untilMs }

        /** Reloads persisted retired epochs (newest first); expired ones and more than [MAX_PREVIOUS_EPOCHS] are dropped. */
        @Synchronized fun restoreRetired(list: List<Retired>, nowMs: Long) {
            retired = list.filter { nowMs <= it.untilMs && it.epoch < epoch }.sortedByDescending { it.epoch }.take(MAX_PREVIOUS_EPOCHS)
        }

        /** Installs a newer epoch; an older or equal one is ignored (replayed GROUP_KEY). The epoch it replaces stays
         *  valid for decrypting for [PREVIOUS_GRACE_MS]; only the last [MAX_PREVIOUS_EPOCHS] are kept. Returns true if
         *  the new epoch was newer. */
        @Synchronized fun rotate(newEpoch: Int, newKey: ByteArray, nowMs: Long): Boolean {
            if (newEpoch <= epoch) return false
            retired = (listOf(Retired(epoch, key, nowMs + PREVIOUS_GRACE_MS)) + retired.filter { nowMs <= it.untilMs })
                .take(MAX_PREVIOUS_EPOCHS)
            epoch = newEpoch; key = newKey
            return true
        }

        private val nonces = NonceCounter()

        /** A23: counter nonce + platform cipher. Pass [random] only to force the old random-nonce BC path (tests/vectors). */
        fun encrypt(aad: ByteArray, plaintext: ByteArray, random: SecureRandom? = null): ByteArray =
            if (random == null) MeshCrypto.encryptFrame(key, aad, plaintext, nonces) else MeshCrypto.encrypt(key, aad, plaintext, random)

        /** Tries the current epoch, then each retired epoch still inside its window, newest first. */
        fun decrypt(aad: ByteArray, blob: ByteArray, nowMs: Long): ByteArray? {
            MeshCrypto.decrypt(key, aad, blob)?.let { return it }
            for (r in retired) {
                if (nowMs > r.untilMs) continue
                MeshCrypto.decrypt(r.key, aad, blob)?.let { return it }
            }
            return null
        }

        companion object {
            /** How long a retired epoch still decrypts after the rekey that retired it. */
            const val PREVIOUS_GRACE_MS = 600_000L
            /** How many retired epochs are kept at most. */
            const val MAX_PREVIOUS_EPOCHS = 3
        }
    }

    // ── GROUP_KEY (44) plaintext ─────────────────────────────────────────────
    class GroupKeyMsg(val groupId: String, val epoch: Int, val key: ByteArray)

    /** [groupIdLen u8][groupId UTF-8][epoch u32 BE][key 32]. This is what is SEALED to a member's mesh key. */
    fun encodeGroupKey(m: GroupKeyMsg): ByteArray {
        val gid = m.groupId.toByteArray(Charsets.UTF_8)
        require(gid.size in 1..64 && m.key.size == KEY_BYTES)
        return ByteBuffer.allocate(1 + gid.size + 4 + KEY_BYTES).put(gid.size.toByte()).put(gid).putInt(m.epoch).put(m.key).array()
    }

    fun decodeGroupKey(b: ByteArray): GroupKeyMsg? {
        if (b.size < 1 + 1 + 4 + KEY_BYTES) return null
        return try {
            val buf = ByteBuffer.wrap(b)
            val n = buf.get().toInt() and 0xFF
            if (n < 1 || n > 64 || buf.remaining() != n + 4 + KEY_BYTES) return null
            val gid = ByteArray(n).also { buf.get(it) }
            val epoch = buf.int
            GroupKeyMsg(String(gid, Charsets.UTF_8), epoch, ByteArray(KEY_BYTES).also { buf.get(it) })
        } catch (_: Exception) { null }
    }

    // ── sealed box to an Ed25519 MESH key ────────────────────────────────────
    private val SEAL_INFO = "ocp-mesh-seal-v1".toByteArray()

    /** eph X25519 pub(32) || nonce(12) || ChaCha20-Poly1305(HKDF-SHA256(ECDH(eph, X25519(recipientEdPub)), salt = ephPub||recipientX, info "ocp-mesh-seal-v1")). */
    fun seal(plaintext: ByteArray, recipientEdPub: ByteArray, random: SecureRandom = SecureRandom()): ByteArray {
        val eph = X25519PrivateKeyParameters(random)
        val ephPub = eph.generatePublicKey().encoded
        val recipientX = X25519Bridge.publicKeyFrom(recipientEdPub)
        val shared = ByteArray(32)
        X25519Agreement().apply { init(eph) }.calculateAgreement(X25519PublicKeyParameters(recipientX, 0), shared, 0)
        val key = sealKey(shared, ephPub, recipientX)
        return ephPub + encrypt(key, ephPub, plaintext, random)
    }

    /** [sharedWithEph] computes ECDH(my mesh X25519 scalar, ephemeral pub) — supplied by OfflineIdentity on device. */
    fun open(sealed: ByteArray, myEdPub: ByteArray, sharedWithEph: (ByteArray) -> ByteArray): ByteArray? {
        if (sealed.size < 32 + OVERHEAD) return null
        val ephPub = sealed.copyOfRange(0, 32)
        return try {
            val key = sealKey(sharedWithEph(ephPub), ephPub, X25519Bridge.publicKeyFrom(myEdPub))
            decrypt(key, ephPub, sealed.copyOfRange(32, sealed.size))
        } catch (_: Exception) { null }
    }

    private fun sealKey(shared: ByteArray, ephPub: ByteArray, recipientX: ByteArray): ByteArray {
        val gen = HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(shared, ephPub + recipientX, SEAL_INFO)) }
        return ByteArray(32).also { gen.generateBytes(it, 0, 32) }
    }
}
