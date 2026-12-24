package com.opencall.relay.offline

/**
 * A21: the pure decisions behind the SOS fixes (no Android types, unit-testable).
 *
 * Evidence this answers: one SOS press rebroadcast every ~30 s forever (seq 4,6,7,9, same carrier msgId), every copy acked
 * (seenBy=1/1) yet never slowing down; and the press ended a live group call and turned on BEACON mode while charging.
 */
object SosPolicy {
    const val ALERT_INTERVAL_MS = 30_000L

    /** True when the sender has seen acks from everyone it knows about (and knows at least one peer). */
    fun allAcked(acked: Int, total: Int): Boolean = total > 0 && acked >= total

    enum class Kind { FIRST, UPDATE }

    /** Receiver: by (sender, episode). A sender already holding an ACTIVE entry is an update (silent: no sound, no vibration, no
     *  re-ack). Anything else is a first alert, even when the frame is flagged isUpdate (we missed the original: never lose it). */
    fun classify(previousActive: Boolean?, active: Boolean): Kind = if (active && previousActive == true) Kind.UPDATE else Kind.FIRST

    /** Only the first alert (and un-flagged repeats from a sender we had cleared) is acked; flagged refreshes are not. */
    fun shouldAck(active: Boolean, isUpdateFlag: Boolean, kind: Kind): Boolean = active && !(isUpdateFlag && kind == Kind.UPDATE)

    // ── A27: update policy once every known peer acked ───────────────────────
    const val MIN_UPDATE_GAP_MS = 60_000L
    const val MAX_UPDATE_GAP_MS = 120_000L
    const val MOVED_THRESHOLD_M = 25.0
    /** How often an acked sender merely LOOKS at whether an update is due (nothing is sent by this tick itself). */
    const val UPDATE_CHECK_MS = 10_000L

    /** After the all-acked point: no timed repeats. An update goes out only if the position moved more than 25 m (and at least
     *  60 s since the last frame), or 120 s have passed since the last frame. */
    fun shouldSendUpdate(movedMeters: Double, sinceLastMs: Long): Boolean =
        sinceLastMs >= MIN_UPDATE_GAP_MS && (movedMeters > MOVED_THRESHOLD_M || sinceLastMs >= MAX_UPDATE_GAP_MS)

    /** Metres between two E7 fixes; "no fix now" = 0 (nothing new to say), "first fix after none" = counts as moved. */
    fun movedMeters(lastHadFix: Boolean, lastLatE7: Int, lastLonE7: Int, hasFix: Boolean, latE7: Int, lonE7: Int): Double {
        if (!hasFix) return 0.0
        if (!lastHadFix) return Double.MAX_VALUE
        val r = 6_371_000.0
        val p1 = Math.toRadians(lastLatE7 / 1e7); val p2 = Math.toRadians(latE7 / 1e7)
        val dp = p2 - p1; val dl = Math.toRadians((lonE7 - lastLonE7) / 1e7)
        val a = Math.sin(dp / 2).let { it * it } + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2).let { it * it }
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)))
    }

    /** Receiver, by SOS episode id. A known id (seen live, carried, or before a restart) is ALWAYS a silent update of the existing
     *  alert; an unknown id is a first alert. A sender without ids (sosId == 0) falls back to [classify]. */
    fun classifyById(hasId: Boolean, idSeenBefore: Boolean, previousActive: Boolean?, active: Boolean): Kind =
        if (!active) Kind.FIRST
        else if (hasId) (if (idSeenBefore) Kind.UPDATE else Kind.FIRST)
        else classify(previousActive, active)

    fun idString(srcId: Long, sosId: Long): String? = if (sosId == 0L) null else "%016x:%016x".format(srcId, sosId)

    /** BEACON mode sheds radios to save battery: pointless while charging, harmful while a group is connected. */
    fun beaconMayAutoEngage(groupConnected: Boolean, charging: Boolean): Boolean = !groupConnected && !charging

    /** Even once engaged, links that carry an active call are never duty-cycled. */
    fun mayDutyCycleLinks(callActive: Boolean): Boolean = !callActive
}
