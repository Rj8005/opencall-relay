package com.opencall.relay.online

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.opencall.relay.online.CallSignals.Phase
import com.opencall.relay.push.OcpMessagingService
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A2.5: account-to-account audio calls as NATIVE WebRTC over the signal server's call flow (see [CallSignals]).
 * One call at a time. Signaling goes through [OnlineSession]; media is peer-to-peer (STUN + short-lived TURN from
 * ocp-node). Nothing here touches the phone network or a phone number.
 */
class OnlineCallEngine private constructor(context: Context) {
    fun interface Listener { fun onChanged(phase: Phase, reason: String?) }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val session = OnlineSession.get(app)
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile var phase: Phase = Phase.IDLE
        private set
    var callId: String? = null
        private set
    var peerOcp: String? = null
        private set
    var peerName: String? = null
        private set
    private var isCaller = false
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var track: AudioTrack? = null
    private val pendingIce = ArrayList<IceCandidate>()
    private var remoteSet = false
    private var savedAudioMode = AudioManager.MODE_NORMAL

    init {
        session.addMessageListener { type, json -> main.post { onSignal(type, json) } }
    }

    fun addListener(l: Listener) { listeners.add(l); l.onChanged(phase, null) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    private fun set(p: Phase, reason: String? = null) {
        if (phase == p && reason == null) return
        phase = p
        session.setCallActive(p != Phase.IDLE)
        listeners.forEach { it.onChanged(p, reason) }
    }

    /** Places a call to "@user" or "ocp:<hex>". Returns a failure reason, or null when the call was started. */
    fun placeCall(to: String): String? {
        if (phase != Phase.IDLE) return "Already in a call"
        if (!OnlineAccount.isSignedIn(app)) return "Sign in to an online account first"
        if (!ThinPipe.allowsCalls(OnlineMessaging.get(app).thinMode())) return "This connection is text-only — calls are off"
        resetCall()
        isCaller = true
        peerName = to
        set(Phase.DIALING)
        session.setCallActive(true)
        // the session may still be connecting: give it a few seconds
        sendWhenRegistered(CallSignals.call(to), 8_000L) { ok ->
            if (!ok) endLocal("Can't reach the server")
        }
        return null
    }

    fun answer() {
        if (phase != Phase.INCOMING) return
        val id = callId ?: return
        isCaller = false
        set(Phase.CONNECTING)
        session.send(CallSignals.answer(id))
        startAudioRouting()
    }

    fun decline() {
        val id = callId
        if (phase == Phase.INCOMING && id != null) session.send(CallSignals.reject(id))
        endLocal("Declined")
    }

    fun hangup() {
        if (phase == Phase.IDLE) return
        session.send(CallSignals.hangup(peerOcp, callId))
        endLocal("Call ended")
    }

    fun setMuted(muted: Boolean) { track?.setEnabled(!muted) }
    fun setSpeaker(on: Boolean) { audio.isSpeakerphoneOn = on }

    // ── signaling ────────────────────────────────────────────────────────────
    private fun onSignal(type: String, j: JSONObject) {
        when (type) {
            "ringing" -> {
                callId = j.optString("callId").ifEmpty { callId }
                peerOcp = j.optString("to").takeIf { it.startsWith("ocp:") } ?: peerOcp   // @username resolved by the server
                set(CallSignals.next(phase, type, isCaller))
            }
            "incoming_call" -> {
                if (phase != Phase.IDLE) {
                    // busy: tell the server so the caller is not left ringing
                    j.optString("callId").takeIf { it.isNotEmpty() }?.let { session.send(CallSignals.reject(it)) }
                    return
                }
                resetCall()
                callId = j.optString("callId")
                peerOcp = j.optString("from").ifEmpty { j.optString("fromOcp") }
                peerName = j.optString("fromName").ifEmpty { peerOcp }
                isCaller = false
                set(Phase.INCOMING)
                showIncoming()
            }
            "answered" -> {
                if (isCaller && phase != Phase.IDLE) {
                    set(CallSignals.next(phase, type, true))
                    startAudioRouting()
                    createPeer(offer = true)
                }
            }
            "call_connected" -> set(CallSignals.next(phase, type, isCaller))
            "sdp_offer" -> if (!isCaller && phase != Phase.IDLE) {
                peerOcp = j.optString("from").ifEmpty { peerOcp }
                CallSignals.parseSdp(j)?.let { handleOffer(it) }
            }
            "sdp_answer" -> if (isCaller) CallSignals.parseSdp(j)?.let { setRemote(SessionDescription(SessionDescription.Type.ANSWER, it)) }
            "ice" -> CallSignals.parseCandidate(j)?.let { c ->
                val ic = IceCandidate(c.sdpMid, c.sdpMLineIndex, c.sdp)
                if (remoteSet) pc?.addIceCandidate(ic) else pendingIce.add(ic)
            }
            "rejected" -> endLocal("Call declined")
            "hangup", "call.hangup" -> endLocal("Call ended")
            "unavailable" -> endLocal("They are not available")
            "error" -> if (phase == Phase.DIALING || phase == Phase.RINGING_OUT) endLocal(j.optString("reason", "error"))
        }
    }

    private fun sendWhenRegistered(fields: LinkedHashMap<String, Any?>, waitMs: Long, done: (Boolean) -> Unit) {
        val deadline = android.os.SystemClock.elapsedRealtime() + waitMs
        val tick = object : Runnable {
            override fun run() {
                if (phase == Phase.IDLE) return
                if (session.send(LinkedHashMap(fields))) { done(true); return }
                if (android.os.SystemClock.elapsedRealtime() >= deadline) { done(false); return }
                main.postDelayed(this, 250)
            }
        }
        tick.run()
    }

    private fun showIncoming() {
        val i = Intent(app, OnlineCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(OnlineCallActivity.EXTRA_INCOMING, true)
        try { app.startActivity(i) } catch (_: Exception) { /* background start blocked: the notification below is the way in */ }
        OcpMessagingService.notifyCall(app, callId ?: "call")
    }

    // ── WebRTC ───────────────────────────────────────────────────────────────
    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(app).setEnableInternalTracer(false).createInitializationOptions()
        )
        val adm = JavaAudioDeviceModule.builder(app)
            .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseHardwareAcousticEchoCanceler(true).setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        return PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory().also { factory = it }
    }

    private fun iceServers(): List<PeerConnection.IceServer> {
        val list = arrayListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
        val acct = OnlineAccount.get(app)?.key
        val turn = acct?.let { try { TurnClient.fetch(it) } catch (_: Exception) { null } }
        if (turn != null) list.add(PeerConnection.IceServer.builder(turn.urls).setUsername(turn.username).setPassword(turn.credential).createIceServer())
        return list
    }

    private fun createPeer(offer: Boolean) {
        Thread({
            val servers = iceServers()           // network (TURN) off the main thread
            main.post { buildPeer(servers, offer) }
        }, "OcpTurn").start()
    }

    private fun buildPeer(servers: List<PeerConnection.IceServer>, offer: Boolean) {
        if (phase == Phase.IDLE) return
        try {
            val f = ensureFactory()
            val cfg = PeerConnection.RTCConfiguration(servers).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
            pc = f.createPeerConnection(cfg, object : PeerConnection.Observer {
                override fun onIceCandidate(c: IceCandidate) {
                    val to = peerOcp ?: return
                    main.post { session.send(CallSignals.ice(to, c.sdp, c.sdpMid, c.sdpMLineIndex)) }
                }
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    Log.d("OnlineCall", "ICE $s")
                    main.post {
                        if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) set(Phase.CONNECTED)
                        if (s == PeerConnection.IceConnectionState.FAILED) { session.send(CallSignals.hangup(peerOcp, callId)); endLocal("Connection lost") }
                    }
                }
                override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {}
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(d: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
            })
            val source = f.createAudioSource(MediaConstraints())
            track = f.createAudioTrack("audio0", source).also { it.setEnabled(true); pc?.addTrack(it, listOf("s0")) }
            if (offer) {
                pc?.createOffer(object : SdpObs() {
                    override fun onCreateSuccess(sd: SessionDescription) {
                        pc?.setLocalDescription(SdpObs(), sd)
                        val to = peerOcp
                        if (to != null) main.post { session.send(CallSignals.sdpOffer(to, sd.description)) }
                    }
                }, MediaConstraints().apply { mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true")) })
            }
        } catch (e: Exception) {
            Log.e("OnlineCall", "peer setup failed: ${e.javaClass.simpleName}")
            endLocal("Call setup failed")
        }
    }

    private fun handleOffer(sdp: String) {
        // callee: we may receive the offer before our own peer exists
        Thread({
            val servers = iceServers()
            main.post {
                if (phase == Phase.IDLE) return@post
                buildPeer(servers, offer = false)
                setRemote(SessionDescription(SessionDescription.Type.OFFER, sdp)) {
                    pc?.createAnswer(object : SdpObs() {
                        override fun onCreateSuccess(sd: SessionDescription) {
                            pc?.setLocalDescription(SdpObs(), sd)
                            val to = peerOcp
                            if (to != null) main.post { session.send(CallSignals.sdpAnswer(to, callId, sd.description)) }
                        }
                    }, MediaConstraints())
                }
            }
        }, "OcpTurn").start()
    }

    private fun setRemote(sd: SessionDescription, then: (() -> Unit)? = null) {
        pc?.setRemoteDescription(object : SdpObs() {
            override fun onSetSuccess() {
                main.post {
                    remoteSet = true
                    pendingIce.forEach { pc?.addIceCandidate(it) }; pendingIce.clear()
                    then?.invoke()
                }
            }
            override fun onSetFailure(e: String?) { Log.w("OnlineCall", "setRemote failed: $e") }
        }, sd)
    }

    private open class SdpObs : SdpObserver {
        override fun onCreateSuccess(sd: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) { Log.w("OnlineCall", "sdp create failed: $e") }
        override fun onSetFailure(e: String?) {}
    }

    // ── audio routing + teardown ─────────────────────────────────────────────
    private fun startAudioRouting() {
        savedAudioMode = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    private fun resetCall() {
        callId = null; peerOcp = null; peerName = null; remoteSet = false; pendingIce.clear(); isCaller = false
    }

    private fun endLocal(reason: String?) {
        try { pc?.close() } catch (_: Exception) {}
        pc = null; track = null
        audio.isSpeakerphoneOn = false
        if (phase != Phase.IDLE) { try { audio.mode = savedAudioMode } catch (_: Exception) {} }
        try { app.getSystemService(android.app.NotificationManager::class.java).cancel(OcpMessagingService.CALL_NOTIF_ID) } catch (_: Exception) {}
        remoteSet = false; pendingIce.clear()
        set(Phase.IDLE, reason ?: "Call ended")
    }

    companion object {
        @Volatile private var instance: OnlineCallEngine? = null
        fun get(context: Context): OnlineCallEngine =
            instance ?: synchronized(this) { instance ?: OnlineCallEngine(context.applicationContext).also { instance = it } }
    }
}
