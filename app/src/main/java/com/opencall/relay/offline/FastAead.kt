package com.opencall.relay.offline

import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A23: ChaCha20-Poly1305 (RFC 8439) through the platform provider (Conscrypt on Android 9+ as "ChaCha20/Poly1305/NoPadding", the
 * JDK as "ChaCha20-Poly1305") instead of the pure-Java BouncyCastle engine, on a cached Cipher per thread. Byte-identical output.
 * Anything unexpected returns "unavailable" and the caller uses BouncyCastle, so this can only make the common case faster.
 */
internal object FastAead {
    sealed class Result {
        class Plain(val bytes: ByteArray) : Result()
        object BadTag : Result()
        object Unavailable : Result()
    }

    private val NAMES = listOf("ChaCha20/Poly1305/NoPadding", "ChaCha20-Poly1305")
    @Volatile private var disabled = false

    private class State(val cipher: Cipher) { var keyRef: ByteArray? = null; var spec: SecretKeySpec? = null }
    private val tl = ThreadLocal<State?>()

    private fun state(): State? {
        if (disabled) return null
        tl.get()?.let { return it }
        for (n in NAMES) {
            try { return State(Cipher.getInstance(n)).also { tl.set(it) } } catch (_: Exception) { }
        }
        disabled = true
        return null
    }

    private fun spec(s: State, key: ByteArray): SecretKeySpec {
        val cached = s.spec
        if (cached != null && (s.keyRef === key || s.keyRef!!.contentEquals(key))) return cached
        return SecretKeySpec(key, "ChaCha20").also { s.spec = it; s.keyRef = key }
    }

    /** nonce || ct || tag, or null if the platform cipher is unusable. */
    fun encrypt(key: ByteArray, aad: ByteArray, plaintext: ByteArray, nonce: ByteArray): ByteArray? {
        val s = state() ?: return null
        return try {
            s.cipher.init(Cipher.ENCRYPT_MODE, spec(s, key), IvParameterSpec(nonce))
            s.cipher.updateAAD(aad)
            val out = ByteArray(MeshCrypto.NONCE_BYTES + plaintext.size + MeshCrypto.TAG_BYTES)
            System.arraycopy(nonce, 0, out, 0, MeshCrypto.NONCE_BYTES)
            s.cipher.doFinal(plaintext, 0, plaintext.size, out, MeshCrypto.NONCE_BYTES)
            out
        } catch (_: Exception) { null }
    }

    fun decrypt(key: ByteArray, aad: ByteArray, blob: ByteArray): Result {
        val s = state() ?: return Result.Unavailable
        return try {
            s.cipher.init(Cipher.DECRYPT_MODE, spec(s, key), IvParameterSpec(blob, 0, MeshCrypto.NONCE_BYTES))
            s.cipher.updateAAD(aad)
            Result.Plain(s.cipher.doFinal(blob, MeshCrypto.NONCE_BYTES, blob.size - MeshCrypto.NONCE_BYTES))
        } catch (_: AEADBadTagException) { Result.BadTag }
        catch (_: Exception) { Result.Unavailable }
    }
}
