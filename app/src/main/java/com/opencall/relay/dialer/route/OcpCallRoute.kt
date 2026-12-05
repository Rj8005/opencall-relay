package com.opencall.relay.dialer.route

/**
 * A2.5: internet calls. [OcpCallRoute] reaches an OpenCall ACCOUNT (an @username or "ocp:<hex>" address) as native
 * WebRTC through the signal server; [OcpPstnRoute] reaches a PHONE NUMBER through the opencall.space page's JsSIP
 * (the app only asks the page to dial; see OcpCallWebView.dial). Neither touches the SIM. Emergency numbers never get
 * here — PhoneTabController hands them to the platform dialer first.
 */

/** What the account route needs from the online stack — an interface so the route is unit-testable. */
interface OnlineCallPlacer {
    fun isReady(): Boolean
    /** Starts the call; returns a failure reason or null on success. */
    fun place(to: String): String?
}

class OcpCallRoute(private val placer: OnlineCallPlacer = NotSignedInPlacer) : CallRoute {
    override val id: String = "ocp"

    override fun canReach(target: CallTarget): Reachability =
        if (target.ocpAddress != null && placer.isReady()) Reachability.available(CostHint.FREE) else Reachability.unavailable()

    override fun place(target: CallTarget): CallHandle {
        val to = target.ocpAddress ?: return RejectedHandle("ocp", target, "Not an OpenCall account")
        val failure = placer.place(to)
        return if (failure == null) AcceptedHandle("ocp", target) else RejectedHandle("ocp", target, failure)
    }

    private object NotSignedInPlacer : OnlineCallPlacer {
        override fun isReady() = false
        override fun place(to: String): String? = "Sign in to an online account first"
    }
}

/** Asks the Tab-1 WebView (JsSIP) to dial a phone number; false when it can't be done right now. */
fun interface PstnDialer { fun dial(number: String): Boolean }

class OcpPstnRoute(private val dialer: PstnDialer) : CallRoute {
    override val id: String = "ocp-pstn"

    override fun canReach(target: CallTarget): Reachability =
        if (target.e164Number != null) Reachability.available(CostHint.METERED) else Reachability.unavailable()

    override fun place(target: CallTarget): CallHandle {
        val n = target.e164Number ?: return RejectedHandle("ocp-pstn", target, "No phone number")
        return if (dialer.dial(n)) AcceptedHandle("ocp-pstn", target) else RejectedHandle("ocp-pstn", target, "OpenCall dialer isn't ready — open the International tab once")
    }
}

internal class AcceptedHandle(override val routeId: String, override val target: CallTarget) : CallHandle {
    override val requestAccepted: Boolean = true
    override val failureReason: String? = null
    override fun disconnect() { /* the in-call UI owns the lifecycle */ }
}

internal class RejectedHandle(override val routeId: String, override val target: CallTarget, override val failureReason: String?) : CallHandle {
    override val requestAccepted: Boolean = false
    override fun disconnect() {}
}
