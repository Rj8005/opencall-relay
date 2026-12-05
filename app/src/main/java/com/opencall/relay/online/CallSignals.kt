package com.opencall.relay.online

import org.json.JSONObject

/**
 * A2.5: pure builders/parsers for the signal server's call flow (taken from server.js + the PWA):
 *   caller:  {type:"call", to:"@user"|"ocp:<hex>"}  ->  ringing{callId}  ->  answered{callId}  -> sdp_offer{to, sdp}
 *   callee:  incoming_call{callId, from, fromName}  -> {type:"answer", callId}  -> call_connected  -> sdp_answer{to, callId, sdp}
 *   both:    ice{to, candidate}, hangup{with, callId}; callee decline = reject{callId}.
 * In the direct (account-to-account) flow `sdp` is the plain SDP STRING and `candidate` is the RTCIceCandidate JSON.
 */
object CallSignals {
    enum class Phase { IDLE, DIALING, RINGING_OUT, INCOMING, CONNECTING, CONNECTED }

    fun call(to: String, video: Boolean = false): LinkedHashMap<String, Any?> =
        linkedMapOf<String, Any?>("type" to "call", "to" to to).also { if (video) it["video"] = true }
    fun answer(callId: String) = linkedMapOf<String, Any?>("type" to "answer", "callId" to callId)
    fun reject(callId: String) = linkedMapOf<String, Any?>("type" to "reject", "callId" to callId)
    fun hangup(with: String?, callId: String?): LinkedHashMap<String, Any?> =
        linkedMapOf<String, Any?>("type" to "hangup").also { m -> if (with != null) m["with"] = with; if (callId != null) m["callId"] = callId }
    fun sdpOffer(to: String, sdp: String) = linkedMapOf<String, Any?>("type" to "sdp_offer", "to" to to, "sdp" to sdp)
    fun sdpAnswer(to: String, callId: String?, sdp: String) =
        linkedMapOf<String, Any?>("type" to "sdp_answer", "to" to to).also { m -> if (callId != null) m["callId"] = callId; m["sdp"] = sdp }
    fun ice(to: String, candidate: String, sdpMid: String?, sdpMLineIndex: Int) =
        linkedMapOf<String, Any?>("type" to "ice", "to" to to,
            "candidate" to linkedMapOf<String, Any?>("candidate" to candidate, "sdpMid" to sdpMid, "sdpMLineIndex" to sdpMLineIndex))

    class Candidate(val sdp: String, val sdpMid: String?, val sdpMLineIndex: Int)

    /** An incoming `ice` message's candidate (RTCIceCandidate JSON). Null when unusable. */
    fun parseCandidate(msg: JSONObject): Candidate? {
        val c = msg.optJSONObject("candidate") ?: return null
        val sdp = c.optString("candidate")
        if (sdp.isEmpty()) return null
        return Candidate(sdp, if (c.has("sdpMid") && !c.isNull("sdpMid")) c.optString("sdpMid") else null, c.optInt("sdpMLineIndex", 0))
    }

    /** SDP as sent by the PWA (string) or, defensively, as {type, sdp}. */
    fun parseSdp(msg: JSONObject): String? = when (val s = msg.opt("sdp")) {
        is String -> s.takeIf { it.isNotEmpty() }
        is JSONObject -> s.optString("sdp").takeIf { it.isNotEmpty() }
        else -> null
    }

    /** Pure phase machine. Returns the new phase for a server message type given the current phase and role. */
    fun next(phase: Phase, type: String, isCaller: Boolean): Phase = when (type) {
        "ringing" -> if (phase == Phase.DIALING) Phase.RINGING_OUT else phase
        "answered" -> if (isCaller && (phase == Phase.RINGING_OUT || phase == Phase.DIALING)) Phase.CONNECTING else phase
        "call_connected" -> if (!isCaller && phase == Phase.CONNECTING) Phase.CONNECTED else phase
        "incoming_call" -> if (phase == Phase.IDLE) Phase.INCOMING else phase
        "rejected", "hangup", "call.hangup", "unavailable" -> Phase.IDLE
        else -> phase
    }
}
