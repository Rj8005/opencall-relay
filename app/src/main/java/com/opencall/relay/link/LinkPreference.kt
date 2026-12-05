package com.opencall.relay.link

/** A7.2: when two links to the SAME peer exist, Wi-Fi Direct (TCP) wins over Bluetooth — it carries calls and video; BLE stays as the
 *  fallback for messages, PTT and SOS. Pure so it is unit-tested. */
object LinkPreference {
    /** True if the NEW link should replace the EXISTING one. */
    fun preferNew(existing: LinkClass, new: LinkClass): Boolean = existing == LinkClass.BLE_L2CAP && new == LinkClass.TCP
}
