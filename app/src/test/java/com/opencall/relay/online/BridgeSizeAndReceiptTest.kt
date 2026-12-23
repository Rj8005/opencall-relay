package com.opencall.relay.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeSizeAndReceiptTest {
    private val kib = 1024

    @Test fun `63 KiB through the gateway passes`() =
        assertNull(OnlineMessaging.bridgeBlock(63 * kib, directUplink = false, meshActive = true))

    @Test fun `65 KiB through the gateway is blocked with the clear error`() =
        assertEquals("Too large to send through the gateway, max 64 KB",
            OnlineMessaging.bridgeBlock(65 * kib, directUplink = false, meshActive = true))

    @Test fun `200 KB direct passes`() =
        assertNull(OnlineMessaging.bridgeBlock(200 * kib, directUplink = true, meshActive = true))

    @Test fun `no mesh and no uplink keeps queueing as before`() =
        assertNull(OnlineMessaging.bridgeBlock(200 * kib, directUplink = false, meshActive = false))

    @Test fun `one receipt per thread refers to the newest message`() {
        fun m(id: String, ts: Long) = OnlineMessageStore.Msg(id, "ocp:a", "ocp:a", ts, OnlineMsg.Kind.TEXT, "x", 0, false, OnlineMsg.State.DELIVERED, true, null)
        val pending = (1..300).map { m("id$it", it.toLong()) }.shuffled()
        assertEquals("id300", OnlineMessaging.receiptTarget(pending)!!.id)
        assertNull(OnlineMessaging.receiptTarget(emptyList()))
    }
}
