package com.opencall.relay.offline

import com.opencall.relay.online.AccountCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A2.2: the device cert rides HELLO as an optional trailing field and only verifies for the right mesh key. */
class HelloCertTest {
    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
    private val meshPub = ByteArray(32) { (it + 1).toByte() }

    private fun cert(mesh: ByteArray = meshPub, user: String = "alice", issued: Long = 1_760_000_000L): HelloCert.Cert {
        val sig = acct.sign(AccountCrypto.deviceCertText(AccountCrypto.hex(mesh), acct.ocp, issued))
        return HelloCert.Cert(acct.publicKey, issued, sig, user)
    }

    @Test fun `encode decode round trip`() {
        val c = cert()
        val d = HelloCert.decode(HelloCert.encode(c))!!
        assertEquals(c.ocp, d.ocp); assertEquals(1_760_000_000L, d.issued); assertEquals("alice", d.username)
        assertTrue(c.sig.contentEquals(d.sig))
    }

    @Test fun `a valid cert verifies for its mesh key and shows the username`() {
        val d = HelloCert.decode(HelloCert.encode(cert()))
        assertTrue(HelloCert.verify(d!!, meshPub))
        assertEquals("alice", HelloCert.verifiedUsername(d, meshPub))
    }

    @Test fun `a cert replayed with a DIFFERENT mesh key does not verify`() {
        val d = HelloCert.decode(HelloCert.encode(cert()))!!
        val other = ByteArray(32) { 9 }
        assertFalse(HelloCert.verify(d, other))
        assertNull(HelloCert.verifiedUsername(d, other))
    }

    @Test fun `a tampered username or issued time is not shown`() {
        val d = HelloCert.decode(HelloCert.encode(cert()))!!
        // username is NOT signed; but an illegal one is never shown, and the ocp/issued are signed
        val forgedIssued = HelloCert.Cert(d.accountPub, d.issued + 1, d.sig, d.username)
        assertFalse(HelloCert.verify(forgedIssued, meshPub))
        val illegal = HelloCert.Cert(d.accountPub, d.issued, d.sig, "Bad Name!")
        assertNull(HelloCert.verifiedUsername(illegal, meshPub))
    }

    @Test fun `absent short or unknown-version tails decode to null`() {
        assertNull(HelloCert.decode(ByteArray(0)))
        assertNull(HelloCert.decode(ByteArray(50)))
        val b = HelloCert.encode(cert()); b[0] = 2
        assertNull(HelloCert.decode(b))
        assertNull(HelloCert.verifiedUsername(null, meshPub))
    }

    @Test fun `old HELLO payloads without the field still decode`() {
        // pre-A2.2 payload: nodeId(8) ver(1) pubkey(32) nameLen(1) name caps(1) and nothing after
        val p = java.nio.ByteBuffer.allocate(8 + 1 + 32 + 1 + 2 + 1).apply {
            putLong(5L); put(3); put(meshPub); put(2); put("hi".toByteArray()); put(3)
        }.array()
        val h = MeshSigner.decodeHelloInner(p)
        assertNotNull(h); assertNull(h!!.cert); assertEquals(3, h.capabilities)
    }

    @Test fun `new HELLO payload carries the cert and still has caps`() {
        val certBytes = HelloCert.encode(cert())
        val p = java.nio.ByteBuffer.allocate(8 + 1 + 32 + 1 + 2 + 1 + certBytes.size).apply {
            putLong(5L); put(3); put(meshPub); put(2); put("hi".toByteArray()); put(3); put(certBytes)
        }.array()
        val h = MeshSigner.decodeHelloInner(p)!!
        assertEquals(3, h.capabilities); assertEquals("alice", HelloCert.verifiedUsername(h.cert, meshPub))
    }
}
