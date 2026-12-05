package com.opencall.relay.online

import com.opencall.relay.online.CallSignals.Phase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSignalsTest {
    @Test fun `message shapes match the signal server`() {
        assertEquals("{\"type\":\"call\",\"to\":\"@bob\"}", JsonOut.stringify(CallSignals.call("@bob")))
        assertEquals("{\"type\":\"call\",\"to\":\"@bob\",\"video\":true}", JsonOut.stringify(CallSignals.call("@bob", true)))
        assertEquals("{\"type\":\"answer\",\"callId\":\"c1\"}", JsonOut.stringify(CallSignals.answer("c1")))
        assertEquals("{\"type\":\"reject\",\"callId\":\"c1\"}", JsonOut.stringify(CallSignals.reject("c1")))
        assertEquals("{\"type\":\"hangup\",\"with\":\"ocp:x\",\"callId\":\"c1\"}", JsonOut.stringify(CallSignals.hangup("ocp:x", "c1")))
        assertEquals("{\"type\":\"sdp_offer\",\"to\":\"ocp:x\",\"sdp\":\"v=0\"}", JsonOut.stringify(CallSignals.sdpOffer("ocp:x", "v=0")))
        assertEquals("{\"type\":\"sdp_answer\",\"to\":\"ocp:x\",\"callId\":\"c1\",\"sdp\":\"v=0\"}", JsonOut.stringify(CallSignals.sdpAnswer("ocp:x", "c1", "v=0")))
    }

    @Test fun `ice candidate round trips`() {
        val m = JsonOut.stringify(CallSignals.ice("ocp:x", "candidate:1 1 udp 1 1.2.3.4 5 typ host", "0", 0))
        val c = CallSignals.parseCandidate(JSONObject(m))!!
        assertEquals("candidate:1 1 udp 1 1.2.3.4 5 typ host", c.sdp); assertEquals("0", c.sdpMid); assertEquals(0, c.sdpMLineIndex)
        assertNull(CallSignals.parseCandidate(JSONObject("{\"candidate\":{}}")))
        assertNull(CallSignals.parseCandidate(JSONObject("{}")))
    }

    @Test fun `sdp accepts the PWA string form and the object form`() {
        assertEquals("v=0", CallSignals.parseSdp(JSONObject("{\"sdp\":\"v=0\"}")))
        assertEquals("v=0", CallSignals.parseSdp(JSONObject("{\"sdp\":{\"type\":\"offer\",\"sdp\":\"v=0\"}}")))
        assertNull(CallSignals.parseSdp(JSONObject("{}")))
    }

    @Test fun `caller phases`() {
        var p = Phase.DIALING
        p = CallSignals.next(p, "ringing", true); assertEquals(Phase.RINGING_OUT, p)
        p = CallSignals.next(p, "answered", true); assertEquals(Phase.CONNECTING, p)
        assertEquals(Phase.IDLE, CallSignals.next(p, "hangup", true))
    }

    @Test fun `callee phases and busy handling`() {
        assertEquals(Phase.INCOMING, CallSignals.next(Phase.IDLE, "incoming_call", false))
        assertEquals(Phase.CONNECTED, CallSignals.next(Phase.CONNECTING, "call_connected", false))
        // a second incoming call while busy does not change the phase of the first
        assertEquals(Phase.CONNECTED, CallSignals.next(Phase.CONNECTED, "incoming_call", false))
        assertEquals(Phase.IDLE, CallSignals.next(Phase.RINGING_OUT, "rejected", true))
        assertEquals(Phase.IDLE, CallSignals.next(Phase.DIALING, "unavailable", true))
    }

    @Test fun `turn credentials are validated like the PWA`() {
        val ok = TurnClient.parse(JSONObject("{\"urls\":[\"turn:t.example:3478\",\"turns:t.example:5349\"],\"username\":\"u\",\"credential\":\"c\"}"))
        assertNotNull(ok); assertEquals(2, ok!!.urls.size)
        assertNull(TurnClient.parse(JSONObject("{\"urls\":[\"http://evil\"],\"username\":\"u\",\"credential\":\"c\"}")))
        assertNull(TurnClient.parse(JSONObject("{\"urls\":[\"turn:t:1\"],\"username\":\"\",\"credential\":\"c\"}")))
        assertNull(TurnClient.parse(JSONObject("{\"username\":\"u\",\"credential\":\"c\"}")))
        assertNotNull(TurnClient.parse(JSONObject("{\"urls\":\"turn:t:1\",\"username\":\"u\",\"credential\":\"c\"}")))
    }

    @Test fun `dial bridge answers only the opencall dot space origin`() {
        val ok = com.opencall.relay.international.OcpCallWebView.Companion::isDialTarget
        assertTrue(ok("https://opencall.space/"))
        assertTrue(ok("https://opencall.space/dial?x=1"))
        assertFalse(ok("http://opencall.space/"))
        assertFalse(ok("https://opencall.space.evil.com/"))
        assertFalse(ok("https://evil.com/https://opencall.space/"))
        assertFalse(ok("https://opencall.space@evil.com/"))
        assertFalse(ok(null))
    }
}
