package com.opencall.relay.offline

/**
 * A21: the pure decisions behind the SOS fixes (no Android types, unit-testable).
 *
 * Evidence this answers: one SOS press rebroadcast every ~30 s forever (seq 4,6,7,9, same carrier msgId), every copy acked
 * (seenBy=1/1) yet never slowing down; and the press ended a live group call and turned on BEACON mode while charging.
 */
object SosPolicy {
    const val ALERT_INTERVAL_MS = 30_000L
    /** Once every known peer acked: only a position refresh, flagged isUpdate, never faster than this. */
    const val UPDATE_INTERVAL_MS = 60_000L

    /** True when the sender has seen acks from everyone it knows about (and knows at least one peer). */
    fun allAcked(acked: Int, total: Int): Boolean = total > 0 && acked >= total

    /** Delay before the next rebroadcast; a new, un-acked peer (total grows) drops the sender back to the alert cadence. */
    fun nextIntervalMs(acked: Int, total: Int): Long = if (allAcked(acked, total)) UPDATE_INTERVAL_MS else ALERT_INTERVAL_MS

    /** Whether the frame about to go out is the flagged low-rate refresh rather than a full alert. */
    fun isUpdateFrame(acked: Int, total: Int): Boolean = allAcked(acked, total)

    enum class Kind { FIRST, UPDATE }

    /** Receiver: by (sender, episode). A sender already holding an ACTIVE entry is an update (silent: no sound, no vibration, no
     *  re-ack). Anything else is a first alert, even when the frame is flagged isUpdate (we missed the original: never lose it). */
    fun classify(previousActive: Boolean?, active: Boolean): Kind = if (active && previousActive == true) Kind.UPDATE else Kind.FIRST

    /** Only the first alert (and un-flagged repeats from a sender we had cleared) is acked; flagged refreshes are not. */
    fun shouldAck(active: Boolean, isUpdateFlag: Boolean, kind: Kind): Boolean = active && !(isUpdateFlag && kind == Kind.UPDATE)

    /** BEACON mode sheds radios to save battery: pointless while charging, harmful while a group is connected. */
    fun beaconMayAutoEngage(groupConnected: Boolean, charging: Boolean): Boolean = !groupConnected && !charging

    /** Even once engaged, links that carry an active call are never duty-cycled. */
    fun mayDutyCycleLinks(callActive: Boolean): Boolean = !callActive
}
