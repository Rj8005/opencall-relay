package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MeshChatRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val G = MeshFrame.BROADCAST_ID
    private fun id(n: Int) = "%032x".format(n)
    private fun repo(f: File? = null, now: () -> Long = { 1_000L }) = MeshChatRepository(f, now)

    @Test fun `wire round trip`() {
        val i = ChatWire.newId()
        val (hex, text) = ChatWire.decodeMsg(ChatWire.encodeMsg(i, "héllo"))!!
        assertEquals(ChatWire.hex(i), hex); assertEquals("héllo", text)
        assertEquals(ChatWire.hex(i), ChatWire.decodeAck(ChatWire.encodeAck(i)))
        assertNull(ChatWire.decodeMsg(ByteArray(5))); assertNull(ChatWire.decodeAck(ByteArray(5)))
    }

    @Test fun `4 frames in 50 ms with the panel closed are all stored and counted unread`() {
        val r = repo()
        var heard = 0
        r.addListener { if (it is MeshChatRepository.Event.Incoming) heard++ }
        // identical text in the same instant: the old (sender, second, body-hash) dedupe would have kept ONE
        (1..4).forEach { assertTrue(r.receive(id(it), G, 7, "peer", "ok", tsMs = 5_000L + it * 12)) }
        assertEquals(4, r.messages(G).size); assertEquals(4, heard); assertEquals(4, r.unread(G)); assertEquals(4, r.unreadTotal())
    }

    @Test fun `duplicates are dropped by msgId only`() {
        val r = repo()
        assertTrue(r.receive(id(1), G, 7, "p", "hi")); assertFalse(r.receive(id(1), G, 7, "p", "hi"))
        assertFalse(r.receive(id(1), G, 8, "q", "different body, same id"))
        assertTrue(r.receive(id(2), G, 7, "p", "hi"))     // same text, new id: kept
        assertEquals(2, r.size())
    }

    @Test fun `out of order arrival is shown in send order`() {
        val r = repo()
        r.receive(id(3), G, 7, "p", "third", tsMs = 3_000); r.receive(id(1), G, 7, "p", "first", tsMs = 1_000); r.receive(id(2), G, 7, "p", "second", tsMs = 2_000)
        assertEquals(listOf("first", "second", "third"), r.messages(G).map { it.text })
    }

    @Test fun `survives a process restart including unread and ack state`() {
        val f = File(tmp.root, "chat.json")
        val a = repo(f)
        a.receive(id(1), G, 7, "p", "in")
        a.addOutgoing(id(2), G, 1, "out"); a.markAcked(id(2), 7)
        val b = repo(f)
        assertEquals(2, b.size()); assertEquals(1, b.unread(G))
        assertEquals(setOf(7L), b.get(id(2))!!.ackedBy); assertEquals(MeshChatRepository.State.DELIVERED, b.get(id(2))!!.state)
        assertFalse(b.receive(id(1), G, 7, "p", "in"))      // dedupe survives the restart too
        b.markThreadRead(G); assertEquals(0, repo(f).unread(G))
    }

    @Test fun `200 messages in a burst all persist`() {
        val f = File(tmp.root, "c200.json")
        val r = repo(f)
        (1..200).forEach { assertTrue(r.receive(id(it), if (it % 2 == 0) G else 9L, 7, "p", "m$it", tsMs = it.toLong())) }
        val b = repo(f)
        assertEquals(200, b.size()); assertEquals(200, b.unreadTotal())
        assertEquals(100, b.messages(G).size)
    }

    @Test fun `resend backoff until acked then stops, per peer`() {
        var t = 0L
        val r = repo(null) { t }
        r.addOutgoing(id(1), G, 1, "hello", tsMs = 0)
        val roster = setOf(7L, 8L)
        assertTrue(r.dueResends({ roster }, now = 1_999).isEmpty())            // first resend only after 2 s
        val d1 = r.dueResends({ roster }, now = 2_000).single(); assertEquals(roster, d1.targets)
        r.noteResent(id(1), now = 2_000)
        assertTrue(r.dueResends({ roster }, now = 5_999).isEmpty())            // then 4 s later
        r.markAcked(id(1), 7)
        val d2 = r.dueResends({ roster }, now = 6_000).single(); assertEquals(setOf(8L), d2.targets)   // only the peer that has not acked
        r.markAcked(id(1), 8)
        assertTrue(r.dueResends({ roster }, now = 600_000).isEmpty())          // everyone acked: stop
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), (0..6).map { ChatResend.delayMs(it) })
    }

    @Test fun `unacked message expires after 24 h and a new peer gets it at once`() {
        val r = repo(null)
        r.addOutgoing(id(1), G, 1, "x", tsMs = 0)
        assertEquals(1, r.dueForNewPeer(9).size)
        assertTrue(r.dueResends({ setOf(7L) }, now = ChatResend.EXPIRY_MS + 1).isEmpty())
        assertEquals(MeshChatRepository.State.EXPIRED, r.get(id(1))!!.state)
        assertTrue(r.dueForNewPeer(9).isEmpty())
    }

    @Test fun `1 to 1 message is resent to its peer until that peer acks`() {
        val r = repo(null)
        r.addOutgoing(id(1), 7L, 1, "x", tsMs = 0)
        assertEquals(setOf(7L), r.dueResends({ t -> setOf(t) }, now = 2_000).single().targets)
        r.markAcked(id(1), 7)
        assertTrue(r.dueResends({ t -> setOf(t) }, now = 600_000).isEmpty())
        assertEquals(MeshChatRepository.State.DELIVERED, r.get(id(1))!!.state)
    }
}
