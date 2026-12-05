package com.opencall.relay.link

import org.junit.Assert.assertEquals
import org.junit.Test

/** A7.1/A7.2: BLE links get the BLE policy (low-layer video only) and TCP keeps the Wi-Fi policy. */
class BleLinkPolicyTest {
    @Test fun `policy follows the link class`() {
        assertEquals(VideoAllowed.LOW_ONLY, LinkPolicy.forClass(LinkClass.BLE_L2CAP).videoAllowed)
        assertEquals(VideoAllowed.ALL, LinkPolicy.forClass(LinkClass.TCP).videoAllowed)
    }
}
