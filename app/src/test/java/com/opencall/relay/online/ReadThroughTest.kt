package com.opencall.relay.online

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadThroughTest {
    private fun out(id: String, ts: Long, thread: String = "ocp:p") =
        OnlineMessageStore.Msg(id, thread, "ocp:me", ts, OnlineMsg.Kind.TEXT, "x", 0, true, OnlineMsg.State.DELIVERED, true, null)
    private val five = (1..5).map { out("m$it", it.toLong()) }

    @Test fun `newest of 5 marks all 5`() =
        assertEquals((1..5).map { "m$it" }, OnlineMessageStore.idsReadThrough(five, "ocp:p", "m5"))

    @Test fun `second marks 1 and 2 only`() =
        assertEquals(listOf("m1", "m2"), OnlineMessageStore.idsReadThrough(five, "ocp:p", "m2"))

    @Test fun `other threads, incoming messages and unknown refs are untouched`() {
        val items = five + out("x1", 1, "ocp:other") + out("in", 1).copy(outgoing = false)
        assertEquals((1..5).map { "m$it" }, OnlineMessageStore.idsReadThrough(items, "ocp:p", "m5"))
        assertEquals(emptyList<String>(), OnlineMessageStore.idsReadThrough(items, "ocp:p", "in"))
        assertEquals(emptyList<String>(), OnlineMessageStore.idsReadThrough(items, "ocp:p", "nope"))
    }

    @Test fun `no downgrade`() {
        // advance() is what applies the state; READ must stay READ and FAILED must stay FAILED
        assertEquals(OnlineMsg.State.READ, OnlineMsg.advance(OnlineMsg.State.READ, OnlineMsg.State.DELIVERED))
        assertEquals(OnlineMsg.State.READ, OnlineMsg.advance(OnlineMsg.State.READ, OnlineMsg.State.READ))
        assertEquals(OnlineMsg.State.FAILED, OnlineMsg.advance(OnlineMsg.State.FAILED, OnlineMsg.State.READ))
    }
}
