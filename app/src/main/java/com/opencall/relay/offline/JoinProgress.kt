package com.opencall.relay.offline

/** B2: the QR/invite join screen's state. Pure so the 30 s rule is testable. */
object JoinProgress {
    const val TIMEOUT_MS = 30_000L
    enum class State { JOINING, JOINED, TIMED_OUT }

    fun of(startedAtMs: Long, nowMs: Long, groupFormed: Boolean): State = when {
        groupFormed -> State.JOINED
        nowMs - startedAtMs >= TIMEOUT_MS -> State.TIMED_OUT
        else -> State.JOINING
    }

    fun joiningText(name: String) = "Joining ${name.take(40)}…"
    fun timeoutText(name: String) = "Couldn't join ${name.take(40)} within 30 seconds. Move closer, check the other phone is hosting, then retry."
}
