package com.opencall.relay

/** Q1: the ONE mapping from internal failure text / reasons to what a person reads. No codes, no stack text, always an action. */
object UserErrors {
    enum class Reason { PERMISSION_DENIED, WIFI_DIRECT_FAILED, PEER_LOST, NO_INTERNET, DIAL_UNAVAILABLE, CAMERA_FAILED, GENERIC }

    fun message(r: Reason): String = when (r) {
        Reason.PERMISSION_DENIED -> "Permission needed. Allow it in Settings > Apps > OpenCall > Permissions, then try again."
        Reason.WIFI_DIRECT_FAILED -> "Couldn't connect to nearby devices. Turn Wi-Fi on, move closer and try again."
        Reason.PEER_LOST -> "Lost contact with the other phone. It may be out of range. Reconnecting when it is back."
        Reason.NO_INTERNET -> "No internet connection. Phone-number calls need internet; calls to nearby phones still work."
        Reason.DIAL_UNAVAILABLE -> "The calling page isn't ready. Reload the International tab and try again."
        Reason.CAMERA_FAILED -> "The camera stopped. Video is retrying; audio continues."
        Reason.GENERIC -> "Something went wrong. Please try again."
    }

    /** Classifies an internal message (never shown as is). */
    fun classify(raw: String?): Reason {
        val s = (raw ?: "").lowercase()
        return when {
            "permission" in s || "securityexception" in s || "denied" in s -> Reason.PERMISSION_DENIED
            "ocpdial" in s || "dial_fn_missing" in s || "dialer isn't available" in s -> Reason.DIAL_UNAVAILABLE
            "capture session" in s || "camera" in s -> Reason.CAMERA_FAILED
            "no internet" in s || "unable to resolve host" in s || "unknownhost" in s || "network is unreachable" in s -> Reason.NO_INTERNET
            "peer lost" in s || "link closed" in s || "disconnected" in s || "connection reset" in s || "broken pipe" in s -> Reason.PEER_LOST
            "p2p" in s || "wifi" in s || "wi-fi" in s || "group" in s || "connect" in s || "socket" in s || "timed out" in s -> Reason.WIFI_DIRECT_FAILED
            else -> Reason.GENERIC
        }
    }

    fun friendly(raw: String?): String = message(classify(raw))
}
