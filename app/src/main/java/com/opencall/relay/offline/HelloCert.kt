package com.opencall.relay.offline

import com.opencall.relay.online.AccountCrypto
import java.nio.ByteBuffer

/**
 * A2.2: the device cert as an OPTIONAL TRAILING field of HELLO (after the caps byte). Old peers stop reading at the
 * caps byte and ignore it. Wire (all big-endian):
 *
 *   0    1   version = 1
 *   1    32  account Ed25519 public key (the "ocp:<hex>" address)
 *   33   4   issued (unix seconds, u32)
 *   37   64  certSig = Ed25519(account key) over "ocp-device-v1|<meshPubHex>|<ocp>|<issued>"
 *   101  1   usernameLen u8 (0 = none)
 *   102  n   username UTF-8
 *
 * The cert binds this phone's MESH key to an ONLINE account; it proves nothing unless it verifies against the very
 * mesh pubkey carried in the same HELLO.
 */
object HelloCert {
    const val VERSION = 1
    private const val FIXED = 1 + 32 + 4 + 64 + 1

    class Cert(val accountPub: ByteArray, val issued: Long, val sig: ByteArray, val username: String) {
        val ocp: String get() = "ocp:" + AccountCrypto.hex(accountPub)
    }

    fun encode(c: Cert): ByteArray {
        val name = c.username.toByteArray(Charsets.UTF_8).let { if (it.size > 20) it.copyOf(20) else it }
        return ByteBuffer.allocate(FIXED + name.size).apply {
            put(VERSION.toByte()); put(c.accountPub); putInt((c.issued and 0xFFFFFFFFL).toInt()); put(c.sig)
            put(name.size.toByte()); put(name)
        }.array()
    }

    /** Null for anything absent, short or of an unknown version — never throws. */
    fun decode(tail: ByteArray): Cert? {
        if (tail.size < FIXED || tail[0].toInt() != VERSION) return null
        return try {
            val b = ByteBuffer.wrap(tail); b.get()
            val pub = ByteArray(32).also { b.get(it) }
            val issued = b.int.toLong() and 0xFFFFFFFFL
            val sig = ByteArray(64).also { b.get(it) }
            val n = b.get().toInt() and 0xFF
            if (b.remaining() < n) return null
            val name = ByteArray(n).also { b.get(it) }
            Cert(pub, issued, sig, String(name, Charsets.UTF_8))
        } catch (_: Exception) { null }
    }

    /** True iff [c] was signed by the account key it names, for exactly this mesh pubkey. */
    fun verify(c: Cert, meshPub: ByteArray): Boolean =
        AccountCrypto.verifyEd25519(c.accountPub, AccountCrypto.deviceCertText(AccountCrypto.hex(meshPub), c.ocp, c.issued), c.sig)

    /** Username to display, or null: only when the cert verifies AND the name is a legal @username. */
    fun verifiedUsername(c: Cert?, meshPub: ByteArray): String? =
        if (c != null && c.username.isNotEmpty() && verify(c, meshPub) && AccountCrypto.isValidUsername(c.username)) c.username else null
}
