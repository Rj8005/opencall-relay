package com.opencall.relay.offline

/**
 * A24: the pure decisions for scaling group video to ~8 devices (no Android types, unit-tested).
 */

/** Step 720p30 -> 540p24 -> 360p15 -> audio only on bad measurements; back up slowly, one step at a time. */
class AdaptiveLadder(private val config: Config = Config(), level: Level = Level.P720_30) {
    enum class Level(val width: Int, val height: Int, val fps: Int, val bitrate: Int) {
        P720_30(1280, 720, 30, 2_000_000),
        P540_24(960, 540, 24, 1_200_000),
        P360_15(640, 360, 15, 500_000),
        AUDIO_ONLY(0, 0, 0, 0);
        val videoOn: Boolean get() = this != AUDIO_ONLY
    }

    data class Config(
        /** Step down when RTT exceeds this. */
        val rttDownMs: Long = 250,
        /** ...or the oldest queued video frame has waited this long (send queue age). */
        val queueAgeDownMs: Long = 400,
        /** ...or the average per-frame media crypto cost exceeds this (CPU budget). */
        val cryptoDownMs: Double = 2.0,
        /** Conditions count as good for stepping UP only below these. */
        val rttUpMs: Long = 150, val queueAgeUpMs: Long = 150, val cryptoUpMs: Double = 1.0,
        /** Consecutive bad samples (1 per second) before stepping down, and the minimum gap between two steps down. */
        val badSamplesToStepDown: Int = 2, val minStepDownGapMs: Long = 3_000,
        /** Continuous good time before stepping up one level (slow, to avoid oscillation). */
        val goodHoldToStepUpMs: Long = 30_000
    )

    data class Sample(val rttMs: Long?, val queueAgeMs: Long, val cryptoAvgMs: Double)

    var level: Level = level; private set
    private var badRun = 0
    private var goodSinceMs = -1L
    private var lastChangeMs = Long.MIN_VALUE / 2

    private fun isBad(s: Sample) = (s.rttMs ?: 0L) > config.rttDownMs || s.queueAgeMs > config.queueAgeDownMs || s.cryptoAvgMs > config.cryptoDownMs
    private fun isGood(s: Sample) = (s.rttMs ?: 0L) < config.rttUpMs && s.queueAgeMs < config.queueAgeUpMs && s.cryptoAvgMs < config.cryptoUpMs

    /** Feed one measurement (about once a second); returns the (possibly new) level. */
    fun update(s: Sample, nowMs: Long): Level {
        if (isBad(s)) {
            goodSinceMs = -1L
            badRun++
            if (badRun >= config.badSamplesToStepDown && nowMs - lastChangeMs >= config.minStepDownGapMs && level != Level.AUDIO_ONLY) {
                level = Level.values()[level.ordinal + 1]; lastChangeMs = nowMs; badRun = 0
            }
        } else {
            badRun = 0
            if (isGood(s)) {
                if (goodSinceMs < 0) goodSinceMs = nowMs
                if (nowMs - goodSinceMs >= config.goodHoldToStepUpMs && level != Level.P720_30) {
                    level = Level.values()[level.ordinal - 1]; lastChangeMs = nowMs; goodSinceMs = nowMs
                }
            } else goodSinceMs = -1L                            // in between: hold, and restart the good-time clock
        }
        return level
    }
}

/** Decoded-tile cap: the device budget, never above [HARD_MAX], reduced when the phone is hot. Thermal ints are PowerManager's. */
object TileCap {
    const val HARD_MAX = 6
    private const val THERMAL_MODERATE = 2
    private const val THERMAL_SEVERE = 3
    fun effective(deviceBudget: Int, thermalStatus: Int, hardMax: Int = HARD_MAX): Int {
        val capped = minOf(deviceBudget, hardMax)
        return when {
            thermalStatus >= THERMAL_SEVERE -> minOf(capped, 2)
            thermalStatus == THERMAL_MODERATE -> minOf(capped, 4)
            else -> capped
        }.coerceAtLeast(1)
    }
}

/** What a group owner / relay sends down one link: [senderId]'s HIGH layer only if the link subscribed to it (null = never subscribed =
 *  everyone, the legacy default); the LOW layer only to a simulcast-capable link that subscribed to it (null = nothing). */
object VideoForward {
    fun high(subscription: Set<Long>?, senderId: Long): Boolean = subscription == null || senderId in subscription
    fun low(subscriptionLow: Set<Long>?, supportsSimulcast: Boolean, senderId: Long): Boolean =
        supportsSimulcast && subscriptionLow != null && senderId in subscriptionLow
}

/** Decoder configure retry: 200 ms, 400, 800, 1600, 3200 — then give up (the tile stays degraded until a new config/surface). */
object DecoderRetry {
    const val MAX_ATTEMPTS = 5
    fun delayMs(attempt: Int): Long? = if (attempt in 0 until MAX_ATTEMPTS) 200L shl attempt else null
}

/** Group-owner band choice: ask for 5 GHz when the radio supports it, fall back to 2.4 GHz if the 5 GHz group cannot be created. */
object BandPlan {
    enum class Band { GHZ_5, GHZ_2_4 }
    fun first(supports5: Boolean, forced24: Boolean): Band = if (supports5 && !forced24) Band.GHZ_5 else Band.GHZ_2_4
    fun afterFailure(tried: Band): Band? = if (tried == Band.GHZ_5) Band.GHZ_2_4 else null
}
