package com.opencall.relay.offline

import com.opencall.relay.online.AccountCrypto
import com.opencall.relay.offline.GatewayWire.Link
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayWireTest {
    private class Mesh(b: Int) {
        val priv = Ed25519PrivateKeyParameters(ByteArray(32) { b.toByte() }, 0)
        val pub = priv.generatePublicKey().encoded
        val nodeId = WireSigning.deriveNodeId(pub)
        val group = "%016x".format(nodeId)
        fun sign(x: ByteArray) = Ed25519Signer().apply { init(true, priv); update(x, 0, x.size) }.generateSignature()
    }

    @Test fun `gw_hello and gw_reach shapes`() {
        val m = listOf(GatewayWire.Member("ocp:" + "ab".repeat(32), 0x1122L))
        assertEquals("{\"type\":\"gw_hello\",\"groupId\":\"g\",\"linkIds\":[\"l1\"],\"members\":[{\"ocp\":\"ocp:${"ab".repeat(32)}\",\"nodeId\":\"0000000000001122\"}]}",
            com.opencall.relay.online.JsonOut.stringify(GatewayWire.gwHello("g", listOf("l1"), m)))
        assertEquals("gw_reach", GatewayWire.gwReach("g", m)["type"])
    }

    @Test fun `mesh_frame carries the exact bytes and survives a round trip`() {
        val raw = ByteArray(300) { (it * 7).toByte() }
        val msg = JSONObject(com.opencall.relay.online.JsonOut.stringify(GatewayWire.meshFrame("link-1", raw)))
        val t = GatewayWire.parseMeshFrame(msg)!!
        assertEquals("link-1", t.linkId); assertArrayEquals(raw, t.raw)
        assertNull(GatewayWire.parseMeshFrame(JSONObject("{\"type\":\"mesh_frame\",\"linkId\":\"x\",\"frame\":\"!!!\"}")))
        assertNull(GatewayWire.parseMeshFrame(JSONObject("{\"type\":\"other\"}")))
    }

    @Test fun `reach list from the server keeps only well-formed members`() {
        val ok = "ocp:" + "cd".repeat(32)
        val j = JSONObject("{\"type\":\"gw_reach\",\"groupId\":\"r\",\"members\":[{\"ocp\":\"$ok\",\"nodeId\":\"00000000000000aa\"},{\"ocp\":\"bad\",\"nodeId\":\"x\"}]}")
        val (g, members) = GatewayWire.parseReach(j)!!
        assertEquals("r", g); assertEquals(1, members.size); assertEquals(0xAAL, members[0].nodeId)
    }

    @Test fun `bridged message is the online envelope byte for byte`() {
        val env = "{\"type\":\"msg\",\"id\":\"00112233445566778899aabbccddeeff\",\"from\":\"ocp:a\",\"to\":\"ocp:b\",\"ts\":1,\"kind\":\"text\",\"ct\":\"AAAA\",\"sig\":\"BBBB\"}"
        val wrapped = GatewayWire.wrapBridged(env)!!
        assertArrayEquals(env.toByteArray(Charsets.UTF_8), wrapped)       // unchanged, not even re-serialised
        assertEquals(env, GatewayWire.unwrapBridged(wrapped))
        assertNull(GatewayWire.wrapBridged("{\"type\":\"call\"}")); assertNull(GatewayWire.wrapBridged("not json"))
        assertNull(GatewayWire.wrapBridged(env + " ".repeat(GatewayWire.MAX_BRIDGED_BYTES)))
        assertNull(GatewayWire.unwrapBridged("junk".toByteArray()))
    }

    @Test fun `twin offer is self-certifying and round trips`() {
        val a = Mesh(1)
        val token = GatewayWire.offerToken(GatewayWire.Offer("a1b2c3d4e5f60718", a.group, a.pub, 3, ByteArray(32) { 4 }))
        val o = GatewayWire.parseOffer(token)!!
        assertEquals(a.group, o.groupId); assertArrayEquals(a.pub, o.adminPub); assertEquals(3, o.epoch); assertArrayEquals(ByteArray(32) { 4 }, o.key)
        assertNull(GatewayWire.parseOffer("ocp-twin:garbage")); assertNull(GatewayWire.parseOffer("hello"))
        // a token whose group id does not match its key is refused
        val forged = GatewayWire.offerToken(GatewayWire.Offer("a1b2c3d4e5f60718", Mesh(2).group, a.pub, 1, ByteArray(32)))
        assertNull(GatewayWire.parseOffer(forged))
    }

    private fun link(a: Mesh, b: Mesh, id: String = "a1b2c3d4e5f60718"): Link = Link(id, a.group, b.group, a.pub, b.pub,
        GatewayWire.signLink(id, a.group, b.group, a::sign), GatewayWire.signLink(id, a.group, b.group, b::sign))

    @Test fun `a link needs BOTH admins' signatures and survives encode decode`() {
        val a = Mesh(1); val b = Mesh(2)
        val l = link(a, b)
        assertTrue(GatewayWire.verifyLink(l))
        val d = GatewayWire.decodeLink(GatewayWire.encodeLink(l))!!
        assertTrue(GatewayWire.verifyLink(d)); assertEquals(l.linkId, d.linkId); assertEquals(a.group, d.groupA)
        // tampered second signature, wrong linkId, swapped keys
        assertFalse(GatewayWire.verifyLink(Link(l.linkId, l.groupA, l.groupB, l.pubA, l.pubB, l.sigA, ByteArray(64))))
        assertFalse(GatewayWire.verifyLink(Link("other-link-id-0000", l.groupA, l.groupB, l.pubA, l.pubB, l.sigA, l.sigB)))
        assertFalse(GatewayWire.verifyLink(Link(l.linkId, l.groupA, l.groupB, l.pubB, l.pubA, l.sigA, l.sigB)))
        assertNull(GatewayWire.decodeLink(ByteArray(20)))
    }

    @Test fun `a group id that is not the signer's nodeId is refused`() {
        val a = Mesh(1); val b = Mesh(2); val c = Mesh(3)
        val id = "a1b2c3d4e5f60718"
        // c signs claiming to be group b
        val l = Link(id, a.group, b.group, a.pub, c.pub, GatewayWire.signLink(id, a.group, b.group, a::sign), GatewayWire.signLink(id, a.group, b.group, c::sign))
        assertFalse(GatewayWire.verifyLink(l))
    }

    @Test fun `twin roster round trips and a member verifies only with a valid device cert`() {
        val acct = AccountCrypto.accountKeyFromMnemonic("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
        val mesh = Mesh(9)
        val issued = 1_760_000_000L
        val sig = acct.sign(AccountCrypto.deviceCertText(AccountCrypto.hex(mesh.pub), acct.ocp, issued))
        val m = GatewayWire.RemoteMember(mesh.nodeId, mesh.pub, acct.publicKey, issued, sig, "alice")
        val r = GatewayWire.Roster("a1b2c3d4e5f60718", "00000000000000bb", 4, ByteArray(32) { 5 }, listOf(m))
        val d = GatewayWire.decodeRoster(GatewayWire.encodeRoster(r))!!
        assertEquals(4, d.remoteEpoch); assertEquals("00000000000000bb", d.remoteGroupId); assertArrayEquals(ByteArray(32) { 5 }, d.remoteGroupKey)
        assertEquals(1, d.members.size); assertEquals("alice", d.members[0].username)
        assertTrue(GatewayWire.verifyRemoteMember(d.members[0]))
        // wrong nodeId for the key / forged cert
        assertFalse(GatewayWire.verifyRemoteMember(GatewayWire.RemoteMember(mesh.nodeId + 1, mesh.pub, acct.publicKey, issued, sig, "alice")))
        assertFalse(GatewayWire.verifyRemoteMember(GatewayWire.RemoteMember(mesh.nodeId, mesh.pub, acct.publicKey, issued + 1, sig, "alice")))
        assertNull(GatewayWire.decodeRoster(GatewayWire.encodeRoster(r) + byteArrayOf(1)))
        assertNotNull(GatewayWire.decodeRoster(GatewayWire.encodeRoster(GatewayWire.Roster("l", "00000000000000bb", 1, ByteArray(32), emptyList()))))
    }
}
