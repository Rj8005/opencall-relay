package com.opencall.relay

import org.junit.Assert.*
import org.junit.Test
import com.opencall.relay.UserErrors.Reason

class UserErrorsTest {
    @Test fun `each failure maps to its reason`() {
        assertEquals(Reason.PERMISSION_DENIED, UserErrors.classify("java.lang.SecurityException: missing permission"))
        assertEquals(Reason.CAMERA_FAILED, UserErrors.classify("capture session config failed"))
        assertEquals(Reason.CAMERA_FAILED, UserErrors.classify("camera open failed (id=0 code=1)"))
        assertEquals(Reason.NO_INTERNET, UserErrors.classify("java.net.UnknownHostException: Unable to resolve host"))
        assertEquals(Reason.DIAL_UNAVAILABLE, UserErrors.classify("window.ocpDial missing"))
        assertEquals(Reason.PEER_LOST, UserErrors.classify("link closed by peer"))
        assertEquals(Reason.WIFI_DIRECT_FAILED, UserErrors.classify("p2p connect failed reason=2"))
        assertEquals(Reason.GENERIC, UserErrors.classify("xyz"))
        assertEquals(Reason.GENERIC, UserErrors.classify(null))
    }
    @Test fun `friendly text never leaks internals and always tells the user what to do`() {
        for (r in Reason.values()) {
            val m = UserErrors.message(r)
            assertTrue(m.length in 20..160); assertFalse(m.contains("Exception")); assertFalse(m.contains("0x"))
        }
        assertFalse(UserErrors.friendly("java.net.UnknownHostException: node.opencall.space").contains("node.opencall"))
    }
}
