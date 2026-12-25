package com.opencall.relay.offline

import com.opencall.relay.offline.ListenerSourceFilter.IfaceAddr
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ListenerSourceFilterTest {
    private fun ip(s: String) = InetAddress.getByName(s)
    private val home = IfaceAddr("wlan0", ip("192.168.1.20"), 24)
    private val p2p = IfaceAddr("p2p-wlan0-0", ip("192.168.49.1"), 24)
    private fun allowed(remote: String, ifaces: List<IfaceAddr>, go: String? = null) =
        ListenerSourceFilter.allowed(ip(remote), ifaces, go?.let { ip(it) })

    @Test fun p2pPeerAccepted() = assertTrue(allowed("192.168.49.37", listOf(home, p2p)))
    @Test fun homeLanPeerRefused() = assertFalse(allowed("192.168.1.50", listOf(home, p2p), "192.168.49.1"))
    @Test fun hotspotInterfacesAccepted() {
        assertTrue(allowed("192.168.43.9", listOf(IfaceAddr("ap0", ip("192.168.43.1"), 24))))
        assertTrue(allowed("10.1.2.3", listOf(IfaceAddr("swlan0", ip("10.1.2.1"), 24))))
    }
    @Test fun groupOwnerInterfaceAccepted() =
        assertTrue(allowed("192.168.49.5", listOf(IfaceAddr("wlan1", ip("192.168.49.20"), 24)), "192.168.49.1"))
    @Test fun failsClosed() {
        assertFalse(allowed("192.168.49.5", emptyList(), "192.168.49.1"))
        assertFalse(allowed("192.168.49.5", listOf(home)))
        assertFalse(ListenerSourceFilter.allowed(null, listOf(p2p), null))
        assertFalse(allowed("8.8.8.8", listOf(IfaceAddr("p2p0", ip("192.168.49.1"), 0))))
        assertFalse(allowed("127.0.0.1", listOf(home, p2p)))
        assertFalse(allowed("fe80::1", listOf(p2p)))
    }
}
