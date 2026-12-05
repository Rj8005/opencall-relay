package com.opencall.relay.dialer

import com.opencall.relay.dialer.route.Availability
import com.opencall.relay.dialer.route.CallTarget
import com.opencall.relay.dialer.route.CostHint
import com.opencall.relay.dialer.route.OcpCallRoute
import com.opencall.relay.dialer.route.OcpPstnRoute
import com.opencall.relay.dialer.route.OnlineCallPlacer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A2.5: account calls go to the online stack, phone numbers to the WebView dialer; neither is the SIM. */
class OcpCallRouteTest {
    private class FakePlacer(var ready: Boolean = true, var failure: String? = null) : OnlineCallPlacer {
        val placed = ArrayList<String>()
        override fun isReady() = ready
        override fun place(to: String): String? { placed.add(to); return failure }
    }

    @Test fun `ids`() {
        assertEquals("ocp", OcpCallRoute().id)
        assertEquals("ocp-pstn", OcpPstnRoute { true }.id)
    }

    @Test fun `account route is available and free for an @username when signed in`() {
        val r = OcpCallRoute(FakePlacer()).canReach(CallTarget(ocpAddress = "@bob"))
        assertEquals(Availability.AVAILABLE, r.availability); assertEquals(CostHint.FREE, r.cost)
    }

    @Test fun `account route is unavailable when signed out, and for plain phone numbers`() {
        assertEquals(Availability.UNAVAILABLE, OcpCallRoute(FakePlacer(ready = false)).canReach(CallTarget(ocpAddress = "@bob")).availability)
        assertEquals(Availability.UNAVAILABLE, OcpCallRoute(FakePlacer()).canReach(CallTarget(e164Number = "+14155550100")).availability)
        assertEquals(Availability.UNAVAILABLE, OcpCallRoute().canReach(CallTarget(ocpAddress = "@bob")).availability)   // default = not signed in
    }

    @Test fun `placing an account call hands the address to the placer`() {
        val p = FakePlacer()
        val h = OcpCallRoute(p).place(CallTarget(ocpAddress = "ocp:" + "ab".repeat(32)))
        assertTrue(h.requestAccepted); assertEquals(listOf("ocp:" + "ab".repeat(32)), p.placed)
    }

    @Test fun `a failing placer gives a rejected handle with its reason`() {
        val h = OcpCallRoute(FakePlacer(failure = "nope")).place(CallTarget(ocpAddress = "@bob"))
        assertFalse(h.requestAccepted); assertEquals("nope", h.failureReason)
    }

    @Test fun `phone numbers go to the web dialer and are metered`() {
        val dialed = ArrayList<String>()
        val route = OcpPstnRoute { dialed.add(it); true }
        assertEquals(CostHint.METERED, route.canReach(CallTarget(e164Number = "+14155550100")).cost)
        assertEquals(Availability.UNAVAILABLE, route.canReach(CallTarget(ocpAddress = "@bob")).availability)
        assertTrue(route.place(CallTarget(e164Number = "+14155550100")).requestAccepted)
        assertEquals(listOf("+14155550100"), dialed)
    }

    @Test fun `phone route reports a clear failure when the web dialer is not ready`() {
        val h = OcpPstnRoute { false }.place(CallTarget(e164Number = "+1"))
        assertFalse(h.requestAccepted); assertTrue(h.failureReason!!.contains("International"))
    }
}
