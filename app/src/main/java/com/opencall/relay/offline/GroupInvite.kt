package com.opencall.relay.offline

import java.nio.ByteBuffer
import java.util.Base64

/**
 * A4.4: the encrypted tap-invite. The invitee advertises its mesh pubkey in DNS-SD TXT (`pk=<base64url Ed25519>`); the
 * host answers with `inv=<base64 sealed box to the invitee>`. The sealed plaintext is signed by the host so the invitee
 * learns WHO invited it and can refuse a stranger's forged invite:
 *
 *   hostPub(32) || sig(64) || ssidLen u8 || ssid || passLen u8 || pass || gidLen u8 || gid || epoch u32 BE || key(32)
 *   sig = Ed25519(hostMesh key) over "ocp-invite-v1" || inviteePub(32) || (everything after sig)
 *
 * The invite is bound to the invitee's pubkey, so it cannot be replayed to a different phone.
 */
object GroupInvite {
    class Invite(val hostPub: ByteArray, val ssid: String, val passphrase: String, val groupId: String, val epoch: Int, val key: ByteArray) {
        val hostNodeId: Long get() = WireSigning.deriveNodeId(hostPub)
    }

    private val CONTEXT = "ocp-invite-v1".toByteArray()
    private const val MAX_FIELD = 63

    private fun body(i: Invite): ByteArray {
        val ssid = i.ssid.toByteArray(); val pass = i.passphrase.toByteArray(); val gid = i.groupId.toByteArray()
        require(ssid.size in 1..MAX_FIELD && pass.size in 8..MAX_FIELD && gid.size in 1..MAX_FIELD && i.key.size == 32)
        return ByteBuffer.allocate(1 + ssid.size + 1 + pass.size + 1 + gid.size + 4 + 32)
            .put(ssid.size.toByte()).put(ssid).put(pass.size.toByte()).put(pass).put(gid.size.toByte()).put(gid).putInt(i.epoch).put(i.key).array()
    }

    /** [sign] signs with the HOST's mesh key. Returns the sealed box (raw bytes), to be Base64-encoded into the TXT record. */
    fun seal(i: Invite, inviteePub: ByteArray, sign: (ByteArray) -> ByteArray): ByteArray {
        val b = body(i)
        val sig = sign(CONTEXT + inviteePub + b)
        return MeshCrypto.seal(i.hostPub + sig + b, inviteePub)
    }

    /** Opens + verifies. Null if it was not sealed to [myPub], is malformed, or the host's signature is wrong. */
    fun open(sealed: ByteArray, myPub: ByteArray, sharedWithEph: (ByteArray) -> ByteArray): Invite? {
        val plain = MeshCrypto.open(sealed, myPub, sharedWithEph) ?: return null
        if (plain.size < 32 + 64 + 3 + 4 + 32) return null
        return try {
            val hostPub = plain.copyOfRange(0, 32)
            val sig = plain.copyOfRange(32, 96)
            val body = plain.copyOfRange(96, plain.size)
            if (!com.opencall.relay.offline.OfflineIdentity.verify(hostPub, CONTEXT + myPub + body, sig)) return null
            val buf = ByteBuffer.wrap(body)
            fun str(): String { val n = buf.get().toInt() and 0xFF; if (n > MAX_FIELD || n > buf.remaining()) throw IllegalArgumentException(); return String(ByteArray(n).also { buf.get(it) }) }
            val ssid = str(); val pass = str(); val gid = str()
            if (buf.remaining() != 4 + 32) return null
            val epoch = buf.int
            Invite(hostPub, ssid, pass, gid, epoch, ByteArray(32).also { buf.get(it) })
        } catch (_: Exception) { null }
    }

    fun toTxt(sealed: ByteArray): String = Base64.getEncoder().encodeToString(sealed)
    fun fromTxt(v: String): ByteArray? = if (v.length > TXT_CHUNK * 2) null else try { Base64.getDecoder().decode(v) } catch (_: Exception) { null }
    fun pkToTxt(edPub: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(edPub)
    fun pkFromTxt(v: String): ByteArray? = try { Base64.getUrlDecoder().decode(v).takeIf { it.size == 32 } } catch (_: Exception) { null }

    /** DNS-SD TXT "key=value" strings are limited to 255 bytes, and the sealed invite is ~330 base64 chars, so it travels
     *  as `inv` (first [TXT_CHUNK] chars) plus `inv2` (the rest, if any). A reader that finds no `inv2` just has one chunk. */
    const val TXT_CHUNK = 248
    fun splitForTxt(b64: String): List<String> = if (b64.length <= TXT_CHUNK) listOf(b64) else listOf(b64.substring(0, TXT_CHUNK), b64.substring(TXT_CHUNK))
    fun joinFromTxt(inv: String?, inv2: String?): String? = if (inv == null) null else inv + (inv2 ?: "")

    /** Every chunk fits one TXT entry (and at most two chunks are ever needed). */
    fun fitsTxt(sealedB64: String): Boolean = sealedB64.length <= TXT_CHUNK * 2 && splitForTxt(sealedB64).all { ("inv2=" + it).toByteArray().size <= 255 }
}
