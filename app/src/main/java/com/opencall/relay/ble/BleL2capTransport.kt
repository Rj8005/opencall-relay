package com.opencall.relay.ble

import android.content.Context
import android.util.Log
import com.opencall.relay.link.LinkStreams
import com.opencall.relay.offline.DiscoveredPeer
import com.opencall.relay.offline.MeshTransport
import com.opencall.relay.offline.TransportCaps
import com.opencall.relay.offline.TransportState
import java.net.InetAddress

/**
 * A7.1: Bluetooth LE L2CAP as a [MeshTransport]. Every link is a [BleLinkManager] link, i.e. it runs the mutually
 * authenticated, encrypted SecureLink handshake before a single mesh frame is exchanged. Connected links are handed to the
 * frame stack through [streamsSink] (OfflineMediaTransport.adoptPeerStreams) — the SAME PeerLink/HELLO/read loop a TCP
 * socket gets. An Android host accepts BLE clients (iPhones) next to Wi-Fi Direct members and the group owner forwards
 * between them like any other links (video is filtered per link by LinkPolicy.BLE_L2CAP).
 */
class BleL2capTransport private constructor(context: Context) : MeshTransport {
    override val id: String = "ble-l2cap"
    // No video or call audio budget over BLE (LinkPolicy), but it can host and carries chat/PTT/SOS; it needs no shared IP network.
    override val capabilities = TransportCaps(canHost = true, canRelay = true, supportsMedia = false, maxPeers = 7, requiresSharedNetwork = false, manualNonContinuous = true)

    private val manager = BleLinkManager(context.applicationContext, OfflineSecureLinkIdentity(context.applicationContext))
    @Volatile private var callbacks: MeshTransport.Callbacks? = null
    /** Where connected links go (set by the owner of the live OfflineMediaTransport). A link with no sink is closed. */
    @Volatile var streamsSink: ((LinkStreams, Boolean) -> Unit)? = null
    @Volatile private var state = TransportState.IDLE
    @Volatile private var lastLinks: List<BleLinkManager.LinkInfo> = emptyList()

    init {
        manager.setListener(object : BleLinkManager.Listener {
            override fun onSnapshot(snapshot: BleLinkManager.Snapshot) {
                lastLinks = snapshot.links
                state = when {
                    snapshot.links.isNotEmpty() -> TransportState.CONNECTED
                    snapshot.role == BleLinkManager.Role.NONE -> TransportState.IDLE
                    else -> TransportState.DISCOVERING
                }
                callbacks?.onPeersChanged(snapshot.links.map { DiscoveredPeer(it.token, "Bluetooth ${it.token.takeLast(5)}", it.nodeId?.let { n -> "%016x".format(n).takeLast(6) }, it.rssi, id) })
            }
            override fun onLinkUp(streams: BleLinkStreams, outbound: Boolean) {
                val sink = streamsSink
                if (sink == null) { Log.w("OFFTRACE", "BLE: link up with no mesh to hand it to — closing"); streams.close(); return }
                sink(streams, outbound)
            }
            override fun onLinkDown(remoteToken: String, remoteNodeId: Long?, reason: String) { Log.d("OFFTRACE", "BLE: link down $remoteToken ($reason)") }
            override fun onError(reason: String) { callbacks?.onTransportError(reason) }
        })
    }

    override fun start(callbacks: MeshTransport.Callbacks) { this.callbacks = callbacks }
    override fun stop() { manager.stop(); state = TransportState.IDLE }

    /** Join role: scan for a BLE host and dial it. */
    override fun startDiscovery() { state = TransportState.DISCOVERING; manager.startJoining() }
    override fun stopDiscovery() { if (manager.currentRole() == BleLinkManager.Role.JOIN) manager.stop() }

    /** BLE has no per-peer invite; "inviting" means joining whichever host the scan finds first. */
    override fun invite(peer: DiscoveredPeer, onOutcome: (Boolean) -> Unit) { manager.startJoining(); onOutcome(true) }

    /** Host role (an Android group owner accepting BLE clients, e.g. iPhones). */
    fun startHosting(beaconWasRunning: Boolean = false) { state = TransportState.DISCOVERING; manager.startHosting(7, beaconWasRunning) }

    override fun currentState(): TransportState = state
    override fun localAddress(): InetAddress? = null

    companion object {
        @Volatile private var instance: BleL2capTransport? = null
        fun get(context: Context): BleL2capTransport =
            instance ?: synchronized(this) { instance ?: BleL2capTransport(context.applicationContext).also { instance = it } }
    }
}
