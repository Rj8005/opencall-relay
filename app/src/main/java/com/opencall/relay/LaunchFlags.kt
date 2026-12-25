package com.opencall.relay

/**
 * L1: the launch scope. ocp-node is not deployed for launch, so every feature that talks to it (directory, push registration,
 * TURN credentials, username sign-in, online messaging, gateway/twin groups) sits behind a BuildConfig flag that is false in release.
 * Everything here is a pure decision on a [Flags] value so the flag-off paths are unit-testable; production reads [current].
 */
object LaunchFlags {
    data class Flags(
        val onlineIdentity: Boolean, val onlineMessaging: Boolean, val push: Boolean,
        val gatewayTwin: Boolean, val adaptiveLadder: Boolean
    )

    @Volatile var current = Flags(BuildConfig.ONLINE_IDENTITY, BuildConfig.ONLINE_MESSAGING, BuildConfig.PUSH, BuildConfig.GATEWAY_TWIN, BuildConfig.ADAPTIVE_LADDER)

    /** The ONE signal-server WebSocket (and anything riding it: online calls, gateway) may only exist with an online identity. */
    fun mayOpenOnlineSession(f: Flags = current) = f.onlineIdentity
    /** Directory / username / contact resolution against ocp-node. */
    fun mayUseDirectory(f: Flags = current) = f.onlineIdentity
    fun mayRegisterPush(f: Flags = current) = f.push && f.onlineIdentity
    /** An incoming FCM message is acted on only when this build ships push. */
    fun mayHandlePush(f: Flags = current) = f.push
    fun mayFetchTurn(f: Flags = current) = f.onlineIdentity
    fun showOnlineAccountEntry(f: Flags = current) = f.onlineIdentity
    fun showOnlineContactsEntry(f: Flags = current) = f.onlineIdentity
    fun showOnlineMessageRows(f: Flags = current) = f.onlineIdentity && f.onlineMessaging
    fun showGatewayEntry(f: Flags = current) = f.onlineIdentity && f.gatewayTwin
    fun mayStartGateway(f: Flags = current) = f.onlineIdentity && f.gatewayTwin
}
