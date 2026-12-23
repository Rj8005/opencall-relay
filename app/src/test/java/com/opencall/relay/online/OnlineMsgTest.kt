package com.opencall.relay.online

import com.opencall.relay.online.OnlineMsg.Kind
import com.opencall.relay.online.OnlineMsg.State
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineMsgTest {
    private val alice = AccountCrypto.accountKeyFromMnemonic("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val bob = AccountCrypto.accountKeyFromMnemonic("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val aliceMk = AccountCrypto.msgKeyFor(alice)
    private val bobMk = AccountCrypto.msgKeyFor(bob)

    private fun send(text: String, kind: Kind = Kind.TEXT, pt: ByteArray = OnlineMsg.textPlain(text)) =
        OnlineMsg.build(alice, bob.ocp, kind, pt, bobMk.publicKey, tsMs = 1_760_000_000_000L)!!

    @Test fun `envelope has exactly the contract fields and a 32-hex id`() {
        val b = send("hi")
        val j = JSONObject(b.json)
        assertEquals(listOf("type", "id", "from", "to", "ts", "kind", "ct", "sig"), b.fields.keys.toList())
        assertEquals("msg", j.getString("type")); assertEquals(alice.ocp, j.getString("from")); assertEquals(bob.ocp, j.getString("to"))
        assertEquals("text", j.getString("kind")); assertTrue(Regex("^[0-9a-f]{32}$").matches(j.getString("id")))
    }

    @Test fun `recipient verifies and opens, text round trips`() {
        val (m, err) = OnlineMsg.open(JSONObject(send("héllo wörld").json), bob, bobMk)
        assertNull(err); assertEquals("héllo wörld", OnlineMsg.textFrom(m!!.plaintext)); assertEquals(alice.ocp, m.from); assertEquals(Kind.TEXT, m.kind)
    }

    @Test fun `a tampered ciphertext or field fails the signature`() {
        val j = JSONObject(send("hi").json)
        val t1 = JSONObject(j.toString()).put("to", bob.ocp.replace('a', 'b').let { if (it == bob.ocp) "ocp:" + "00".repeat(32) else it })
        assertEquals(OnlineMsg.Rejected.NotForMe.reason, OnlineMsg.open(t1, bob, bobMk).second!!.reason)
        val t2 = JSONObject(j.toString()).put("kind", "voice")
        assertEquals(OnlineMsg.Rejected.BadSignature.reason, OnlineMsg.open(t2, bob, bobMk).second!!.reason)
        val t3 = JSONObject(j.toString()).put("ts", 1L)
        assertEquals(OnlineMsg.Rejected.BadSignature.reason, OnlineMsg.open(t3, bob, bobMk).second!!.reason)
        val ct = java.util.Base64.getDecoder().decode(j.getString("ct")); ct[ct.size - 1] = (ct[ct.size - 1].toInt() xor 1).toByte()
        val t4 = JSONObject(j.toString()).put("ct", java.util.Base64.getEncoder().encodeToString(ct))
        assertEquals(OnlineMsg.Rejected.BadSignature.reason, OnlineMsg.open(t4, bob, bobMk).second!!.reason)
    }

    @Test fun `someone else cannot open it, and a forged sender is rejected`() {
        assertEquals(OnlineMsg.Rejected.NotForMe.reason, OnlineMsg.open(JSONObject(send("hi").json), alice, aliceMk).second!!.reason)
        val forged = JSONObject(send("hi").json).put("from", "ocp:" + "11".repeat(32))
        assertEquals(OnlineMsg.Rejected.BadSignature.reason, OnlineMsg.open(forged, bob, bobMk).second!!.reason)
    }

    @Test fun `malformed envelopes are rejected without throwing`() {
        assertEquals(OnlineMsg.Rejected.Malformed.reason, OnlineMsg.open(JSONObject("{}"), bob, bobMk).second!!.reason)
        assertEquals(OnlineMsg.Rejected.Malformed.reason, OnlineMsg.open(JSONObject(send("x").json).put("id", "short"), bob, bobMk).second!!.reason)
        assertEquals(OnlineMsg.Rejected.Malformed.reason, OnlineMsg.open(JSONObject(send("x").json).put("kind", "gif"), bob, bobMk).second!!.reason)
    }

    @Test fun `voice plaintext round trips and is capped`() {
        val audio = ByteArray(5000) { it.toByte() }
        val pt = OnlineMsg.voicePlain(12_345, audio)!!
        val v = OnlineMsg.voiceFrom(pt)!!
        assertEquals(12_345, v.durationMs); assertArrayEquals(audio, v.audio)
        assertNull(OnlineMsg.voicePlain(1, ByteArray(OnlineMsg.MAX_VOICE_BYTES + 1)))
        assertNull(OnlineMsg.voicePlain(1, ByteArray(0)))
        assertNull(OnlineMsg.voiceFrom(byteArrayOf(3, 0, 0, 0, 0, 1)))
        val ogg = OnlineMsg.voiceFrom(OnlineMsg.voicePlain(900, audio, OnlineMsg.VOICE_OGG_OPUS)!!)!!
        assertEquals(OnlineMsg.VOICE_OGG_OPUS, ogg.fmt); assertEquals(OnlineMsg.VOICE_AAC_MP4, v.fmt)
    }

    @Test fun `a max-size voice note still fits the 256 KB mailbox limit`() {
        val b = OnlineMsg.build(alice, bob.ocp, Kind.VOICE, OnlineMsg.voicePlain(30_000, ByteArray(OnlineMsg.MAX_VOICE_BYTES))!!, bobMk.publicKey)
        assertNotNull(b); assertTrue(b!!.json.length <= OnlineMsg.MAX_MESSAGE_BYTES)
        assertNull(OnlineMsg.build(alice, bob.ocp, Kind.TEXT, ByteArray(OnlineMsg.MAX_MESSAGE_BYTES), bobMk.publicKey))
    }

    @Test fun `receipt plaintext round trips`() {
        assertEquals("abc" to "read", OnlineMsg.receiptFrom(OnlineMsg.receiptPlain("abc")))
        assertNull(OnlineMsg.receiptFrom("junk".toByteArray()))
    }

    @Test fun `ticks only move forward`() {
        assertEquals(State.SENT, OnlineMsg.advance(State.SENDING, State.SENT))
        assertEquals(State.DELIVERED, OnlineMsg.advance(State.SENT, State.DELIVERED))
        assertEquals(State.READ, OnlineMsg.advance(State.DELIVERED, State.READ))
        assertEquals(State.READ, OnlineMsg.advance(State.READ, State.DELIVERED))   // late delivered never downgrades read
        assertEquals(State.FAILED, OnlineMsg.advance(State.SENDING, State.FAILED))
        assertEquals(State.DELIVERED, OnlineMsg.advance(State.DELIVERED, State.FAILED))
        assertEquals("✓✓", OnlineMsg.ticks(State.DELIVERED))
    }

    @Test fun `ids are random`() { assertTrue(OnlineMsg.newId() != OnlineMsg.newId()) }
}
