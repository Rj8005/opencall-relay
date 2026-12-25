package com.opencall.relay.offline

/** B1: what the sender's SOS screen says, derived only from existing events (ack count + time since arming). */
object SosUiState {
    /** After this long with no acknowledgement the screen stops saying "Sending…". */
    const val SENDING_WINDOW_MS = 5_000L

    sealed class State {
        object Sending : State()
        data class Acknowledged(val by: Int) : State()
        object NoOneInRange : State()
    }

    fun of(acked: Int, sinceArmedMs: Long): State = when {
        acked > 0 -> State.Acknowledged(acked)
        sinceArmedMs < SENDING_WINDOW_MS -> State.Sending
        else -> State.NoOneInRange
    }

    fun text(s: State): String = when (s) {
        State.Sending -> "Sending…"
        is State.Acknowledged -> "Sent — acknowledged by ${s.by}"
        State.NoOneInRange -> "No one in range yet — still trying"
    }

    /** Spoken by screen readers: says what it means and that tapping cancels. */
    fun description(s: State): String = text(s).replace("—", ",") + ". Double tap to cancel the group alert."
}
