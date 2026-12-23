package com.opencall.relay.offline

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class MeshCryptoTest {
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val aad = MeshCrypto.aad(3, 0x1111L, MeshFrame.BROADCAST_ID, 4)

    // a mesh identity for the sealed-box tests
    private class Mesh(seedByte: Int) {
        val seed = ByteArray(32) { seedByte.toByte() }
        val priv = Ed25519PrivateKeyParameters(seed, 0)
        val pub = priv.generatePublicKey().encoded
        fun sign(b: ByteArray) = Ed25519Signer().apply { init(true, priv); update(b, 0, b.size) }.generateSignature()
        fun sharedWith(ephX: ByteArray): ByteArray {
            val shared = ByteArray(32)
            X25519Agreement().apply { init(X25519PrivateKeyParameters(X25519Bridge.privateScalarFrom(seed), 0)) }
                .calculateAgreement(X25519PublicKeyParameters(ephX, 0), shared, 0)
            return shared
        }
    }

    @Test fun `encrypt then decrypt round trips and adds exactly 28 bytes`() {
        val pt = "hello mesh".toByteArray()
        val blob = MeshCrypto.encrypt(key, aad, pt)
        assertEquals(pt.size + MeshCrypto.OVERHEAD, blob.size)
        assertArrayEquals(pt, MeshCrypto.decrypt(key, aad, blob))
    }

    @Test fun `empty payloads are fine`() {
        assertArrayEquals(ByteArray(0), MeshCrypto.decrypt(key, aad, MeshCrypto.encrypt(key, aad, ByteArray(0))))
    }

    @Test fun `wrong key, tampered ciphertext, tampered nonce or truncation all fail`() {
        val blob = MeshCrypto.encrypt(key, aad, "secret".toByteArray())
        assertNull(MeshCrypto.decrypt(ByteArray(32) { 9 }, aad, blob))
        assertNull(MeshCrypto.decrypt(key, aad, blob.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }))
        assertNull(MeshCrypto.decrypt(key, aad, blob.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }))
        assertNull(MeshCrypto.decrypt(key, aad, blob.copyOf(blob.size - 1)))
        assertNull(MeshCrypto.decrypt(key, aad, ByteArray(10)))
    }

    @Test fun `the header is authenticated - a frame moved to another src, dst or type does not open`() {
        val blob = MeshCrypto.encrypt(key, aad, "x".toByteArray())
        assertNull(MeshCrypto.decrypt(key, MeshCrypto.aad(3, 0x2222L, MeshFrame.BROADCAST_ID, 4), blob))
        assertNull(MeshCrypto.decrypt(key, MeshCrypto.aad(3, 0x1111L, 0x5L, 4), blob))
        assertNull(MeshCrypto.decrypt(key, MeshCrypto.aad(3, 0x1111L, MeshFrame.BROADCAST_ID, 35), blob))
    }

    @Test fun `ttl and length are NOT in the AAD, so relays may decrement ttl`() {
        // aad() has no ttl parameter by construction: the same AAD is used at every hop
        val a = MeshCrypto.aad(3, 1L, 2L, 4)
        assertEquals(18, a.size)
    }

    @Test fun `relay renamed media types share one canonical AAD type`() {
        assertEquals(2, MeshCrypto.normalizeType(37)); assertEquals(3, MeshCrypto.normalizeType(38))
        assertEquals(1, MeshCrypto.normalizeType(39)); assertEquals(2, MeshCrypto.normalizeType(40))
        assertArrayEquals(MeshCrypto.aad(3, 1, 2, 2), MeshCrypto.aad(3, 1, 2, 37))
        assertArrayEquals(MeshCrypto.aad(3, 1, 2, 3), MeshCrypto.aad(3, 1, 2, 38))
    }

    @Test fun `nonces are random so two encryptions of the same plaintext differ`() {
        assertFalse(MeshCrypto.encrypt(key, aad, "x".toByteArray()).contentEquals(MeshCrypto.encrypt(key, aad, "x".toByteArray())))
    }

    @Test fun `which types are encrypted`() {
        for (t in intArrayOf(7, 44, 45, 46)) assertFalse("type $t must stay plaintext", MeshCrypto.isEncryptedType(t))
        for (t in intArrayOf(4, 5, 11, 20, 25, 35, 41, 43, 47, 48, 49, 50)) assertTrue("type $t must be encrypted", MeshCrypto.isEncryptedType(t))
        // ENCRYPT_MEDIA = true: video/audio too
        assertTrue(MeshCrypto.ENCRYPT_MEDIA)
        for (t in intArrayOf(1, 2, 3, 37, 38, 39, 40)) assertTrue("media type $t", MeshCrypto.isEncryptedType(t))
    }

    // ── group key state / rekey ──────────────────────────────────────────────
    @Test fun `current epoch decrypts, a previous epoch decrypts within 10 minutes, then it expires`() {
        val g = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 1, key)
        val old = g.encrypt(aad, "carried".toByteArray())
        assertTrue(g.rotate(2, ByteArray(32) { 7 }, nowMs = 1_000L))
        assertEquals(2, g.epoch)
        // previous epoch
        assertArrayEquals("carried".toByteArray(), g.decrypt(aad, old, nowMs = 1_000L + 599_000L))
        assertArrayEquals("carried".toByteArray(), g.decrypt(aad, old, nowMs = 1_000L + MeshCrypto.GroupKeys.PREVIOUS_GRACE_MS))
        // expired epoch
        assertNull(g.decrypt(aad, old, nowMs = 1_000L + MeshCrypto.GroupKeys.PREVIOUS_GRACE_MS + 1))
        // current epoch, any time
        assertArrayEquals("new".toByteArray(), g.decrypt(aad, g.encrypt(aad, "new".toByteArray()), nowMs = 99_999_999L))
    }

    @Test fun `the previous 3 epochs are kept, the 4th back is dropped`() {
        val g = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 1, key)
        val blobs = HashMap<Int, ByteArray>()
        blobs[1] = g.encrypt(aad, "e1".toByteArray())
        for (e in 2..5) { assertTrue(g.rotate(e, ByteArray(32) { e.toByte() }, nowMs = e * 1_000L)); blobs[e] = g.encrypt(aad, "e$e".toByteArray()) }
        val now = 6_000L
        assertEquals(5, g.epoch)
        for (e in 2..5) assertArrayEquals("epoch $e", "e$e".toByteArray(), g.decrypt(aad, blobs[e]!!, now))   // current + 3 previous
        assertNull("epoch 1 is 4 back", g.decrypt(aad, blobs[1]!!, now))
    }

    @Test fun `each retired epoch has its own 10 minute window from the rekey that retired it`() {
        val g = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 1, key)
        val e1 = g.encrypt(aad, "e1".toByteArray())
        g.rotate(2, ByteArray(32) { 2 }, nowMs = 0L)                       // retires epoch 1 at t=0 -> until 600 000
        val e2 = g.encrypt(aad, "e2".toByteArray())
        g.rotate(3, ByteArray(32) { 3 }, nowMs = 300_000L)                 // retires epoch 2 at t=300 000 -> until 900 000
        assertArrayEquals("e1".toByteArray(), g.decrypt(aad, e1, 500_000L))
        assertNull(g.decrypt(aad, e1, 700_000L))
        assertArrayEquals("e2".toByteArray(), g.decrypt(aad, e2, 700_000L))
        assertNull(g.decrypt(aad, e2, 900_001L))
    }

    @Test fun `retired epochs can be restored after a restart and expired ones are dropped`() {
        val g = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 1, key)
        val e1 = g.encrypt(aad, "e1".toByteArray())
        g.rotate(2, ByteArray(32) { 2 }, nowMs = 0L)
        val snap = g.retiredSnapshot(100_000L)
        assertEquals(1, snap.size)
        val reloaded = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 2, ByteArray(32) { 2 })
        reloaded.restoreRetired(snap, nowMs = 100_000L)
        assertArrayEquals("e1".toByteArray(), reloaded.decrypt(aad, e1, 200_000L))
        val late = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 2, ByteArray(32) { 2 })
        late.restoreRetired(snap, nowMs = 700_000L)                       // already expired when reloaded
        assertNull(late.decrypt(aad, e1, 700_000L))
    }

    @Test fun `a removed member holding only the old key cannot read the new epoch`() {
        val admin = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 1, key)
        val removed = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 1, key)
        admin.rotate(2, ByteArray(32) { 5 }, 0L)
        assertNull(removed.decrypt(aad, admin.encrypt(aad, "after removal".toByteArray()), 0L))
    }

    @Test fun `an older or equal epoch is ignored (replayed GROUP_KEY)`() {
        val g = MeshCrypto.GroupKeys("00000000000000aa", 0xAAL, 5, key)
        assertFalse(g.rotate(5, ByteArray(32), 0L)); assertFalse(g.rotate(3, ByteArray(32), 0L))
        assertEquals(5, g.epoch); assertArrayEquals(key, g.currentKey())
    }

    // ── GROUP_KEY payload + sealed box ───────────────────────────────────────
    @Test fun `group key message codec round trips and rejects junk`() {
        val m = MeshCrypto.GroupKeyMsg("00000000000000aa", 7, key)
        val d = MeshCrypto.decodeGroupKey(MeshCrypto.encodeGroupKey(m))!!
        assertEquals("00000000000000aa", d.groupId); assertEquals(7, d.epoch); assertArrayEquals(key, d.key)
        assertNull(MeshCrypto.decodeGroupKey(ByteArray(5)))
        assertNull(MeshCrypto.decodeGroupKey(MeshCrypto.encodeGroupKey(m) + byteArrayOf(1)))
    }

    @Test fun `sealed box opens for the addressed mesh key only`() {
        val alice = Mesh(1); val bob = Mesh(2)
        val sealed = MeshCrypto.seal("group key".toByteArray(), bob.pub)
        assertArrayEquals("group key".toByteArray(), MeshCrypto.open(sealed, bob.pub, bob::sharedWith))
        assertNull(MeshCrypto.open(sealed, alice.pub, alice::sharedWith))
        assertNull(MeshCrypto.open(sealed.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }, bob.pub, bob::sharedWith))
        assertNull(MeshCrypto.open(ByteArray(10), bob.pub, bob::sharedWith))
    }

    // ── encrypted tap-invite ─────────────────────────────────────────────────
    private fun invite(host: Mesh) = GroupInvite.Invite(host.pub, "DIRECT-ocp-ABC123", "K7QZP2M4X5N3B6V8", "00000000000000aa", 3, key)

    @Test fun `invite is sealed to the invitee, signed by the host and fits one TXT record`() {
        val host = Mesh(3); val invitee = Mesh(4)
        val sealed = GroupInvite.seal(invite(host), invitee.pub, host::sign)
        val txt = GroupInvite.toTxt(sealed)
        assertTrue("sealed invite is ${txt.length} base64 chars", GroupInvite.fitsTxt(txt))
        assertEquals(txt, GroupInvite.joinFromTxt(GroupInvite.splitForTxt(txt)[0], GroupInvite.splitForTxt(txt).getOrNull(1)))
        assertTrue(GroupInvite.splitForTxt(txt).all { ("inv2=" + it).length <= 255 })
        val got = GroupInvite.open(GroupInvite.fromTxt(txt)!!, invitee.pub, invitee::sharedWith)!!
        assertEquals("DIRECT-ocp-ABC123", got.ssid); assertEquals("K7QZP2M4X5N3B6V8", got.passphrase)
        assertEquals("00000000000000aa", got.groupId); assertEquals(3, got.epoch); assertArrayEquals(key, got.key)
        assertEquals(WireSigning.deriveNodeId(host.pub), got.hostNodeId)
    }

    @Test fun `a third phone cannot open an invite, and an invite replayed to another invitee is refused`() {
        val host = Mesh(3); val invitee = Mesh(4); val other = Mesh(5)
        val sealed = GroupInvite.seal(invite(host), invitee.pub, host::sign)
        assertNull(GroupInvite.open(sealed, other.pub, other::sharedWith))
        // an attacker re-seals the host's plaintext to ANOTHER phone: the host signature binds the original invitee
        val forged = MeshCrypto.seal(MeshCrypto.open(sealed, invitee.pub, invitee::sharedWith)!!, other.pub)
        assertNull(GroupInvite.open(forged, other.pub, other::sharedWith))
    }

    @Test fun `an invite whose host signature is wrong is refused`() {
        val host = Mesh(3); val invitee = Mesh(4); val evil = Mesh(6)
        // signed by someone other than the key it claims
        val bad = GroupInvite.seal(invite(host), invitee.pub, evil::sign)
        assertNull(GroupInvite.open(bad, invitee.pub, invitee::sharedWith))
    }

    @Test fun `pk txt round trips`() {
        val m = Mesh(7)
        assertArrayEquals(m.pub, GroupInvite.pkFromTxt(GroupInvite.pkToTxt(m.pub)))
        assertNull(GroupInvite.pkFromTxt("short"))
    }

    @Test fun `groupId is the admin nodeId hex`() {
        assertEquals("00000000000000aa", GroupKeyVault.groupIdFor(0xAAL))
        assertEquals(0xAAL, GroupKeyVault.parseAdmin("00000000000000aa"))
        assertEquals(-1L, GroupKeyVault.parseAdmin("ffffffffffffffff"))
        assertNull(GroupKeyVault.parseAdmin("nothex"))
        assertNotNull(SecureRandom())
    }
}
