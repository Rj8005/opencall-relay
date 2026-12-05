package com.opencall.relay.link

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPreferenceTest {
    @Test fun `Wi-Fi Direct replaces a Bluetooth link to the same peer`() = assertTrue(LinkPreference.preferNew(LinkClass.BLE_L2CAP, LinkClass.TCP))
    @Test fun `Bluetooth never replaces Wi-Fi Direct`() = assertFalse(LinkPreference.preferNew(LinkClass.TCP, LinkClass.BLE_L2CAP))
    @Test fun `same class keeps the first link`() { assertFalse(LinkPreference.preferNew(LinkClass.TCP, LinkClass.TCP)); assertFalse(LinkPreference.preferNew(LinkClass.BLE_L2CAP, LinkClass.BLE_L2CAP)) }
}
