package com.opencall.relay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushGateTest {
    @Test fun pushMessagesNeedThePushFlag() {
        val off = LaunchFlags.Flags(onlineIdentity = true, onlineMessaging = true, push = false, gatewayTwin = false, adaptiveLadder = false)
        assertFalse(LaunchFlags.mayHandlePush(off))
        assertTrue(LaunchFlags.mayHandlePush(off.copy(push = true)))
    }
}
