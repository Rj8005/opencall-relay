package com.opencall.relay.offline

/**
 * A24: the pure decisions for scaling group video to ~8 devices (no Android types, unit-tested).
 */

/** Step 720p30 -> 540p24 -> 360p15 -> audio only on SUSTAINED bad measurements; back up slowly, one step at a time. */
class AdaptiveLadder(private val config: Config = Config(), level: Level = Level.P720_30) {
    enum class Level(val width: Int, val height: Int, val fps: Int, val bitrate: Int) {
        P720_30(1280, 720, 30, 2_000_000),
        P540_24(960, 540, 24, 1_200_000),
        P360_15(640, 360, 15, 500_000),
        AUDIO_ONLY(0, 0, 0, 0);
        val videoOn: Boolean get() = this != AUDIO_ONLY
    }

    /** A29: every "down" trigger must PERSIST; no single sample (a 2 ms crypto reading on a 59 ms link) ever steps anything down. */
    data class Config(
        /** RTT above this for [rttDownSamples] consecutive 1 s samples (= 5 s). */
        val rttDownMs: Long = 250, val rttDownSamples: Int = 5,
        /** AUDIO_ONLY only when the link has FAILED: median RTT above [failRttMs] for [failSamples] consecutive samples (= 10 s). */
        val failRttMs: Long = 1_000, val failSamples: Int = 10,
        /** Oldest queued video frame older than this for [queueDownSamples] consecutive samples. */
        val queueAgeDownMs: Long = 300, val queueDownSamples: Int = 2,
        /** Smoothed per-frame media crypto cost above this for [cryptoDownSamples] samples: the frame-processing budget is exhausted. */
        val cryptoDownMs: Double = 4.0, val cryptoDownSamples: Int = 10,
        /** "Stable" = all of these, continuously, for [stableUpMs] before one step up. */
        val rttUpMs: Long = 150, val queueAgeUpMs: Long = 150, val cryptoUpMs: Double = 3.0, val stableUpMs: Long = 20_000,
        /** Minimum time between any two steps. */
        val minStepGapMs: Long = 10_000
    )

    data class Sample(val rttMs: Long?, val queueAgeMs: Long, val cryptoAvgMs: Double)

    var level: Level = level; private set
    private var rttRun = 0
    private var failRun = 0
    private val lastRtts = ArrayDeque<Long>()
    /** Median of the last 3 RTT samples (fewer at the start): one outlier can never be the value that is judged. */
    private fun medianRtt(r: Long?): Long? {
        if (r != null) { lastRtts.addLast(r); while (lastRtts.size > 3) lastRtts.removeFirst() }
        if (lastRtts.isEmpty()) return null
        return lastRtts.sorted()[lastRtts.size / 2]
    }
    private var queueRun = 0
    private var cryptoRun = 0
    private var stableSinceMs = -1L
    private var lastChangeMs = Long.MIN_VALUE / 2

    /** Used when a level could not actually be applied (camera would not restart): back to the level that worked, and stay a while. */
    fun force(to: Level, nowMs: Long) { level = to; lastChangeMs = nowMs; rttRun = 0; failRun = 0; queueRun = 0; cryptoRun = 0; stableSinceMs = -1L; lastRtts.clear() }

    /** Feed one measurement (about once a second); returns the (possibly new) level. */
    fun update(s: Sample, nowMs: Long): Level {
        val rtt = medianRtt(s.rttMs)
        rttRun = if ((rtt ?: 0L) > config.rttDownMs) rttRun + 1 else 0
        failRun = if ((rtt ?: 0L) > config.failRttMs) failRun + 1 else 0
        queueRun = if (s.queueAgeMs > config.queueAgeDownMs) queueRun + 1 else 0
        cryptoRun = if (s.cryptoAvgMs > config.cryptoDownMs) cryptoRun + 1 else 0
        val sustainedBad = rttRun >= config.rttDownSamples || queueRun >= config.queueDownSamples || cryptoRun >= config.cryptoDownSamples
        val stable = (rtt ?: 0L) < config.rttUpMs && s.queueAgeMs < config.queueAgeUpMs && s.cryptoAvgMs < config.cryptoUpMs
        val gapOk = nowMs - lastChangeMs >= config.minStepGapMs
        if (sustainedBad) {
            stableSinceMs = -1L
            val floor = if (failRun >= config.failSamples) Level.AUDIO_ONLY else Level.P360_15
            if (gapOk && level.ordinal < floor.ordinal) {
                level = Level.values()[level.ordinal + 1]; lastChangeMs = nowMs; rttRun = 0; queueRun = 0; cryptoRun = 0
            }
        } else if (stable) {
            if (stableSinceMs < 0) stableSinceMs = nowMs
            if (nowMs - stableSinceMs >= config.stableUpMs && gapOk && level != Level.P720_30) {
                level = Level.values()[level.ordinal - 1]; lastChangeMs = nowMs; stableSinceMs = nowMs
            }
        } else stableSinceMs = -1L                       // in between: hold, and restart the stable clock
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
    /** A30: 300 ms, 1 s, 2 s, then give up (a new surfaceCreated/surfaceChanged always retries immediately and starts over). */
    private val SCHEDULE_MS = longArrayOf(300L, 1_000L, 2_000L)
    val MAX_ATTEMPTS = SCHEDULE_MS.size
    fun delayMs(attempt: Int): Long? = if (attempt in SCHEDULE_MS.indices) SCHEDULE_MS[attempt] else null
}

/** Group-owner band choice: ask for 5 GHz when the radio supports it, fall back to 2.4 GHz if the 5 GHz group cannot be created. */
object BandPlan {
    enum class Band { GHZ_5, GHZ_2_4 }
    fun first(supports5: Boolean, forced24: Boolean): Band = if (supports5 && !forced24) Band.GHZ_5 else Band.GHZ_2_4
    fun afterFailure(tried: Band): Band? = if (tried == Band.GHZ_5) Band.GHZ_2_4 else null
}
