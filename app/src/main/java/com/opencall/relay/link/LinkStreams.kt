package com.opencall.relay.link

import java.io.InputStream
import java.io.OutputStream

/** What kind of byte pipe a [LinkStreams] sits on. */
enum class LinkClass { TCP, BLE_L2CAP }

/**
 * A point-in-time quality report for one link; every field is null when the link class can't tell.
 * [rssi] in dBm, [rttMs] round trip, [mtu] in bytes, [estBps] estimated goodput in bits/s,
 * [queueDepth] bytes or frames waiting to be sent (the link class defines which).
 */
data class LinkQuality(
    val rssi: Int? = null,
    val rttMs: Long? = null,
    val mtu: Int? = null,
    val estBps: Long? = null,
    val queueDepth: Int? = null
)

/**
 * A connected, bidirectional byte pipe to one peer, independent of the radio underneath. The frame stack
 * (MeshFrame / PeerLink) only needs [input] and [output]; everything else is bookkeeping and metrics.
 */
interface LinkStreams {
    val input: InputStream
    val output: OutputStream
    val linkClass: LinkClass

    /** Transport-specific, human-readable handle for the remote end (IP address, BLE address). */
    val remoteToken: String

    /** The peer's mesh node id once known (after HELLO or a secure-link handshake); null until then. */
    val remoteNodeId: Long?

    fun close()

    fun quality(): LinkQuality
}
