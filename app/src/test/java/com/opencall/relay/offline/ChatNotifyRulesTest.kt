package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Test

class ChatNotifyRulesTest {
    private val G = MeshFrame.BROADCAST_ID
    private fun id(n: Int) = "%032x".format(n)

    @Test fun `a burst of 8 messages from one sender is ONE notification with count 8, alerting only the first`() {
        val repo = MeshChatRepository(null)
        val alerted = HashSet<Long>(); val ids = HashSet<Int>(); var last: ChatNotifyRules.Post? = null; var alerts = 0
        (1..8).forEach { i ->
            repo.receive(id(i), 7L, 7L, "Asha", "msg $i", tsMs = i.toLong())
            val plan = ChatNotifyRules.onIncoming(repo, openThread = null, record = repo.get(id(i))!!, alertedThreads = alerted)
            val p = plan.post!!; ids.add(p.id); last = p; if (p.alert) alerts++; alerted.add(p.thread)
        }
        assertEquals(1, ids.size)
        assertEquals(8, last!!.count); assertEquals("Asha", last!!.title); assertEquals(1, alerts)
        assertEquals(listOf("msg 4", "msg 5", "msg 6", "msg 7", "msg 8"), last!!.lines)
        assertEquals(8, repo.unreadTotal())
    }

    @Test fun `different senders get their own notification and one group summary count`() {
        val repo = MeshChatRepository(null)
        repo.receive(id(1), 7L, 7L, "Asha", "a"); repo.receive(id(2), 8L, 8L, "Ben", "b"); repo.receive(id(3), G, 8L, "Ben", "to all")
        val plans = (1..3).map { ChatNotifyRules.onIncoming(repo, null, repo.get(id(it))!!, emptySet()) }
        assertEquals(3, plans.map { it.post!!.id }.toSet().size)
        assertEquals("Group chat", plans[2].post!!.title); assertEquals("Ben: to all", plans[2].post!!.lines.single())
        assertEquals(3, plans.last().summaryCount)
    }

    @Test fun `no notification while that thread's panel is open, but another thread still notifies`() {
        val repo = MeshChatRepository(null)
        repo.receive(id(1), 7L, 7L, "Asha", "hi")
        val open = ChatNotifyRules.onIncoming(repo, openThread = 7L, record = repo.get(id(1))!!, alertedThreads = emptySet())
        assertNull(open.post); assertTrue(open.panelOpen)
        val other = ChatNotifyRules.onIncoming(repo, openThread = 9L, record = repo.get(id(1))!!, alertedThreads = emptySet())
        assertNotNull(other.post); assertFalse(other.panelOpen)
        assertTrue(ChatNotifyRules.shouldNotify(null, 7L)); assertFalse(ChatNotifyRules.shouldNotify(7L, 7L))
    }

    @Test fun `reading a thread cancels its notification and the summary once nothing is unread`() {
        val repo = MeshChatRepository(null)
        repo.receive(id(1), 7L, 7L, "Asha", "a"); repo.receive(id(2), 8L, 8L, "Ben", "b")
        repo.markThreadRead(7L)
        val p1 = ChatNotifyRules.onThreadRead(repo, 7L)
        assertEquals(listOf(ChatNotifyRules.notificationId(7L)), p1.cancelIds)         // Ben still unread: summary stays
        repo.markThreadRead(8L)
        val p2 = ChatNotifyRules.onThreadRead(repo, 8L)
        assertEquals(listOf(ChatNotifyRules.notificationId(8L), ChatNotifyRules.SUMMARY_ID), p2.cancelIds)
    }

    @Test fun `unread counts - incoming only, per thread, cleared by read, own messages never count`() {
        val repo = MeshChatRepository(null)
        repo.receive(id(1), 7L, 7L, "Asha", "a"); repo.receive(id(2), 7L, 7L, "Asha", "b"); repo.receive(id(3), G, 8L, "Ben", "c")
        repo.addOutgoing(id(4), 7L, 1L, "mine")
        assertEquals(2, repo.unread(7L)); assertEquals(1, repo.unread(G)); assertEquals(3, repo.unreadTotal())
        val events = ArrayList<MeshChatRepository.Event>(); repo.addListener { events.add(it) }
        repo.markThreadRead(7L); repo.markThreadRead(7L)                                // second call: nothing changed, no event
        assertEquals(0, repo.unread(7L)); assertEquals(1, repo.unreadTotal())
        assertEquals(listOf<MeshChatRepository.Event>(MeshChatRepository.Event.ThreadRead(7L)), events)
    }
}
