package com.opencall.relay.online

/**
 * A8.1/A8.2: how much the current uplink can carry. Pure and unit-tested.
 *  - NORMAL: unmetered, healthy RTT -> everything.
 *  - THIN: metered uplink or RTT > 800 ms -> text first, voice notes only as Opus at 6-8 kbps.
 *  - TEXT_ONLY: bandwidth-constrained (NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED missing) or a satellite transport -> text only.
 */
object ThinPipe {
    enum class Mode { NORMAL, THIN, TEXT_ONLY }

    const val SLOW_RTT_MS = 800
    const val THIN_OPUS_BITRATE = 8_000          // 6-8 kbps; 8 kbps is the top of the range, still intelligible speech

    fun mode(metered: Boolean, rttMs: Int, bandwidthConstrained: Boolean, satellite: Boolean): Mode = when {
        bandwidthConstrained || satellite -> Mode.TEXT_ONLY
        metered || rttMs > SLOW_RTT_MS -> Mode.THIN
        else -> Mode.NORMAL
    }

    fun allowsVoice(m: Mode) = m != Mode.TEXT_ONLY
    fun allowsCalls(m: Mode) = m != Mode.TEXT_ONLY
    fun voiceMustBeOpusThin(m: Mode) = m == Mode.THIN

    /** Outbox order: when thin, every text goes before any voice note (oldest first inside each group); otherwise plain age order. */
    fun <T> order(items: List<T>, mode: Mode, isText: (T) -> Boolean, ageKey: (T) -> Long): List<T> =
        if (mode == Mode.NORMAL) items.sortedBy(ageKey)
        else items.sortedWith(compareBy<T> { if (isText(it)) 0 else 1 }.thenBy(ageKey))
}
