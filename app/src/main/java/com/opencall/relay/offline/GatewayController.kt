package com.opencall.relay.offline

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.opencall.relay.online.AccountCrypto
import com.opencall.relay.online.DirectoryClient
import com.opencall.relay.online.JsonOut
import com.opencall.relay.online.OnlineAccount
import com.opencall.relay.online.OnlineSession
import org.json.JSONObject

/**
 * A5.3-A5.7 / A8.3: the Android side of the gateway. Every opted-in phone announces (GW_ANNOUNCE, every 3 s); all phones
 * run the same [GatewayModel.pick] so they agree on one active gateway + one standby. The ACTIVE gateway keeps the signal
 * WebSocket (its own account identity), says gw_hello / gw_reach, tunnels mesh frames over twin links unchanged (one TTL
 * hop, never video) and uploads BRIDGED_MSG envelopes as they are. It NEVER signs as the author of anything it relays.
 */
class GatewayController(context: Context, private val host: Host) {
    interface Host {
        val localNodeId: Long
        val isGroupOwner: Boolean
        fun sendFrame(dst: Long, type: Byte, payload: ByteArray)
        fun battery(): Pair<Int, Boolean>
        /** Roster members whose device cert verified (nodeId <-> account ocp), INCLUDING this phone when signed in. */
        fun accountMembers(): List<GatewayWire.Member>
        /** Hands a tunneled frame to the local mesh (flood as GO, or via the uplink as a client). */
        fun inject(raw: ByteArray, remoteGroupId: String): Boolean
        fun isRemoteMember(nodeId: Long): Boolean
        /** B6: the signal server's PTT decision / audio for the bridged group. */
        fun onServerPtt(j: JSONObject)
        fun onServerPttAudio(b: ByteArray)
        fun onTwinRoster(r: GatewayWire.Roster, verified: List<GatewayWire.RemoteMember>)
    }

    private val app = context.applicationContext
    private val settings = GatewaySettings.get(app)
    private val session = OnlineSession.get(app)
    private val twins = TwinStore.get(app)
    private val main = Handler(Looper.getMainLooper())
    private val tracker = GatewayModel.Tracker()
    private val loops = GatewayModel.LoopGuard()
    private val pubFromRemote = HashSet<Long>()
    @Volatile private var started = false
    @Volatile var active = false; private set
    @Volatile var standby = false; private set
    private var lastReachMs = 0L
    private var lastProbeMs = 0L
    private var wasRegistered = false

    private val tick = object : Runnable {
        override fun run() {
            if (!started) return
            step(System.currentTimeMillis())
            main.postDelayed(this, GatewayModel.ANNOUNCE_INTERVAL_MS)
        }
    }
    private val sessionListener = OnlineSession.MessageListener { type, j -> if (started) onSession(type, j) }
    private val binaryListener = OnlineSession.BinaryListener { b -> if (started && active) host.onServerPttAudio(b) }
    private val stateListener = OnlineSession.StateListener { s -> main.post { if (s == OnlineSession.State.REGISTERED && active) hello() } }

    fun start() {
        if (started || !com.opencall.relay.LaunchFlags.mayStartGateway()) return
        started = true
        session.addMessageListener(sessionListener); session.addStateListener(stateListener); session.addBinaryListener(binaryListener)
        com.opencall.relay.online.NetworkMonitor.get(app).start()
        main.post(tick)
    }

    fun stop() {
        if (!started) return
        started = false
        main.removeCallbacks(tick)
        session.removeMessageListener(sessionListener); session.removeStateListener(stateListener); session.removeBinaryListener(binaryListener)
        // tell the others we are gone, then release the session
        sendAnnounce(optIn = false)
        active = false; standby = false; session.setGatewayActive(false); updateWakeLock()
        tracker.clear()
    }

    // ── announce + election ──────────────────────────────────────────────────
    private fun myAnnounce(optInOverride: Boolean? = null): GatewayModel.Announce {
        val net = settings.net
        val (bat, charging) = host.battery()
        // A8.4: "Always be the gateway" counts only while charging
        val optIn = optInOverride ?: (settings.enabled || (settings.alwaysGateway && charging))
        return GatewayModel.Announce(optIn, net.validated && OnlineAccount.isSignedIn(app), net.metered, charging, bat, settings.rttMs)
    }

    /** A8.4: a community node keeps the CPU awake (screen off) while it is the active gateway and charging. */
    private var wake: android.os.PowerManager.WakeLock? = null
    private fun updateWakeLock() {
        val want = active && settings.alwaysGateway && host.battery().second
        if (want && wake == null) {
            wake = (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "opencall:gateway").also { it.setReferenceCounted(false); it.acquire(60 * 60_000L) }
        } else if (!want) { try { wake?.release() } catch (_: Exception) {}; wake = null }
    }

    private fun sendAnnounce(optIn: Boolean? = null) {
        val a = myAnnounce(optIn)
        tracker.update(host.localNodeId, a, System.currentTimeMillis())
        if (a.optIn || optIn == false) host.sendFrame(MeshFrame.BROADCAST_ID, GatewayModel.TYPE_GW_ANNOUNCE, GatewayModel.encode(a))
    }

    /** One 10-second step: probe RTT, announce, re-elect, keep the online side in step. */
    fun step(nowMs: Long) {
        if (nowMs - lastProbeMs >= GatewaySettings.PROBE_INTERVAL_MS) { lastProbeMs = nowMs; settings.probeRtt() }
        sendAnnounce()
        reelect(nowMs)
        updateWakeLock()   // also re-evaluates charging / the setting every step
        if (active && nowMs - lastReachMs >= 30_000L) { lastReachMs = nowMs; reach() }
    }

    fun onAnnounce(srcId: Long, payload: ByteArray) {
        val a = GatewayModel.decode(payload) ?: return
        tracker.update(srcId, a, System.currentTimeMillis())
        main.post { reelect(System.currentTimeMillis()) }
    }

    /** Called when a link goes away so a vanished active gateway is replaced without waiting out the stale window. */
    fun onPeerGone(nodeId: Long) { tracker.forget(nodeId); main.post { reelect(System.currentTimeMillis()) } }

    private fun reelect(nowMs: Long) {
        val r = tracker.result(nowMs)
        val me = host.localNodeId
        val nowActive = r.active == me
        standby = r.standby == me
        if (nowActive != active) {
            active = nowActive
            Log.d("OFFTRACE", "GATEWAY: this phone is ${if (active) "ACTIVE" else if (standby) "standby" else "not a gateway"} (active=${r.active?.let { MeshFrame.hex(it) }})")
            session.setGatewayActive(active)
            updateWakeLock()
            if (active) { lastReachMs = 0L; hello() }
            // A5.7/A8.3: a gateway appeared — carried off-mesh items are offered to it through the normal carrier path
        }
    }

    // ── online side ──────────────────────────────────────────────────────────
    private fun groupId(): String = GroupKeyVault.get(app).current()?.groupId ?: MeshFrame.hex(host.localNodeId)

    private fun hello() {
        if (!active || session.state != OnlineSession.State.REGISTERED) return
        session.send(GatewayWire.gwHello(groupId(), twins.completeLinkIds(), host.accountMembers()))
    }

    private fun reach() {
        if (!active || session.state != OnlineSession.State.REGISTERED) return
        session.send(GatewayWire.gwReach(groupId(), host.accountMembers()))
    }

    private fun onSession(type: String, j: JSONObject) {
        when (type) {
            "mesh_frame" -> if (active) GatewayWire.parseMeshFrame(j)?.let { t -> Thread { inboundTunnel(t) }.start() }
            "ptt" -> if (active) host.onServerPtt(j)
            "gw_reach" -> if (active) GatewayWire.parseReach(j)?.let { (g, members) -> Thread { remoteReach(g, members) }.start() }
        }
    }

    // ── mesh -> twin ─────────────────────────────────────────────────────────
    /** Called for every verified frame this phone routed. Tunnels it over each completed twin link if it is allowed to cross. */
    fun onRouted(header: MeshFrame.Header, wirePayload: ByteArray) {
        if (!active || !GatewayModel.canTunnel(header.type.toInt())) return
        if (header.dstId != MeshFrame.BROADCAST_ID && !host.isRemoteMember(header.dstId)) return   // only group-wide or remote-addressed frames cross
        val links = twins.completeLinkIds().takeIf { it.isNotEmpty() } ?: return
        val ttl = GatewayModel.tunnelTtl(header.ttl.toInt()) ?: return
        val raw = MeshFrame.encode(header.srcId, header.dstId, ttl.toByte(), header.type, wirePayload)
        val key = AccountCrypto.sha256Hex(raw.copyOfRange(HDR, raw.size))   // payload (incl. signature) identifies the frame
        val now = System.currentTimeMillis()
        if (!loops.firstTime("out|$key", now)) return
        if (!settings.spend(raw.size.toLong())) { Log.d("OFFTRACE", "GATEWAY: daily data cap reached — frame not tunneled"); return }
        links.forEach { id -> session.send(GatewayWire.meshFrame(id, raw)) }
    }

    // ── twin -> mesh ─────────────────────────────────────────────────────────
    private fun inboundTunnel(t: GatewayWire.Tunneled) {
        val link = twins.get(t.linkId)?.takeIf { it.complete } ?: return
        val header = decodeHeader(t.raw) ?: return
        if (!GatewayModel.canTunnel(header.type.toInt())) return                    // video / local-only types never cross
        val payload = t.raw.copyOfRange(HDR, t.raw.size)
        val key = AccountCrypto.sha256Hex(payload)
        if (!loops.firstTime("out|$key", System.currentTimeMillis())) return           // already tunneled by us
        if (!settings.spend(t.raw.size.toLong())) return
        if (host.inject(t.raw, link.remoteGroup)) Log.d("OFFTRACE", "GATEWAY: injected tunneled frame type=${header.type} from=${MeshFrame.hex(header.srcId)}")
    }

    /** The server tells us who is reachable on the OTHER side of a link: resolve each member's mesh key through the directory
     *  (device certs), verify it, and give our mesh a TWIN_ROSTER. */
    private fun remoteReach(remoteGroup: String, members: List<GatewayWire.Member>) {
        val link = twins.all().firstOrNull { it.complete && it.remoteGroup == remoteGroup } ?: return
        val out = ArrayList<GatewayWire.RemoteMember>()
        for (m in members.take(16)) {
            val rec = DirectoryClient.lookupKey(m.ocp) ?: continue
            val acctPub = AccountCrypto.ocpToPub(m.ocp) ?: continue
            for (d in rec.devices) {
                val mesh = try { AccountCrypto.unhex(d.meshPubHex) } catch (_: Exception) { continue }
                if (mesh.size != 32 || WireSigning.deriveNodeId(mesh) != m.nodeId) continue
                val rm = GatewayWire.RemoteMember(m.nodeId, mesh, acctPub, d.issued, try { AccountCrypto.unb64(d.certSig) } catch (_: Exception) { continue }, rec.username ?: "")
                if (GatewayWire.verifyRemoteMember(rm)) { out.add(rm); break }
            }
        }
        val roster = GatewayWire.Roster(link.linkId, link.remoteGroup, link.remoteEpoch, link.remoteKey, out)
        host.onTwinRoster(roster, out)
        // our mesh learns the same list (encrypted under OUR group key by the normal send path)
        host.sendFrame(MeshFrame.BROADCAST_ID, GatewayWire.TYPE_TWIN_ROSTER, GatewayWire.encodeRoster(roster))
    }

    // ── PTT through the server (B6) ──────────────────────────────────────────
    /** The id of the current active gateway (null if none) — mesh phones accept the server's PTT decisions only from it. */
    fun activeGatewayId(): Long? = tracker.lastActive

    fun sendPttCtrl(channel: Long, op: PttModel.Op) {
        if (active) session.send(linkedMapOf("type" to "ptt", "channel" to "%016x".format(channel), "op" to op.server))
    }

    fun sendPttAudio(channel: Long, seq: Int, opus: ByteArray) {
        if (active) session.sendBinary(PttModel.encodeServerAudio(channel, seq, opus))
    }

    // ── BRIDGED_MSG (A5.5 / A8.3) ────────────────────────────────────────────
    /** Uploads a bridged online envelope exactly as received. Returns false when this phone has no usable uplink. */
    fun uploadBridged(envelope: String): Boolean {
        if (!settings.net.validated || !settings.canSpend(envelope.length.toLong())) return false
        val ok = session.sendRaw(envelope)
        if (ok) settings.spend(envelope.length.toLong())
        return ok
    }

    companion object {
        /** ver+src+dst+ttl+type+len, see MeshFrame. */
        const val HDR = 23
        fun decodeHeader(raw: ByteArray): MeshFrame.Header? = try {
            if (raw.size < HDR) null else MeshFrame.decodeHeader(java.io.DataInputStream(java.io.ByteArrayInputStream(raw))).takeIf { it.length == raw.size - HDR && it.ttl > 0 }
        } catch (_: Exception) { null }
        fun idOf(env: String): String? = try { JSONObject(env).optString("id").takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
    }
}
