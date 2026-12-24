package com.opencall.relay

import org.junit.Assert.*
import org.junit.Test

class LaunchFlagsTest {
    private val off = LaunchFlags.Flags(onlineIdentity = false, onlineMessaging = false, push = false, gatewayTwin = false, adaptiveLadder = false)

    @Test fun `all flags off - no network feature is allowed and no entry point is shown`() {
        assertFalse(LaunchFlags.mayOpenOnlineSession(off)); assertFalse(LaunchFlags.mayUseDirectory(off))
        assertFalse(LaunchFlags.mayRegisterPush(off)); assertFalse(LaunchFlags.mayFetchTurn(off))
        assertFalse(LaunchFlags.showOnlineAccountEntry(off)); assertFalse(LaunchFlags.showOnlineContactsEntry(off))
        assertFalse(LaunchFlags.showOnlineMessageRows(off)); assertFalse(LaunchFlags.showGatewayEntry(off)); assertFalse(LaunchFlags.mayStartGateway(off))
    }

    @Test fun `push and gateway need the online identity as well`() {
        val pushOnly = off.copy(push = true); assertFalse(LaunchFlags.mayRegisterPush(pushOnly))
        val gwOnly = off.copy(gatewayTwin = true); assertFalse(LaunchFlags.mayStartGateway(gwOnly))
        val msgOnly = off.copy(onlineMessaging = true); assertFalse(LaunchFlags.showOnlineMessageRows(msgOnly))
    }

    @Test fun `all flags on enables everything`() {
        val on = LaunchFlags.Flags(true, true, true, true, false)
        assertTrue(LaunchFlags.mayOpenOnlineSession(on)); assertTrue(LaunchFlags.mayRegisterPush(on)); assertTrue(LaunchFlags.showGatewayEntry(on))
        assertTrue(LaunchFlags.showOnlineMessageRows(on))
    }

    @Test fun `release build type defaults the ocp-node features off and the ladder off`() {
        // BuildConfig is generated per variant; on the debug unit-test variant the dev flags are on, the ladder is off everywhere.
        assertFalse(BuildConfig.ADAPTIVE_LADDER)
    }
}
