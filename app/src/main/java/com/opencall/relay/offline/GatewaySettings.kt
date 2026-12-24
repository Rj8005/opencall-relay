package com.opencall.relay.offline

import android.content.Context
import com.opencall.relay.online.NetworkMonitor
import com.opencall.relay.online.OcpHttp
import okhttp3.Request

/**
 * A5.1/A5.2: this phone's gateway opt-in (OFF by default), its daily data cap and counter, and the live uplink quality.
 * The cap and counter are persisted per local calendar day.
 */
class GatewaySettings private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("opencall", Context.MODE_PRIVATE)
    private val monitor = NetworkMonitor.get(context)

    /** "Share internet with this group" — off by default. */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(v) { prefs.edit().putBoolean(KEY_ENABLED, v).apply() }

    /** B8 / A8.4: "Always be the gateway" (community node) — only counts while charging. */
    var alwaysGateway: Boolean
        get() = prefs.getBoolean(KEY_ALWAYS, false)
        set(v) { prefs.edit().putBoolean(KEY_ALWAYS, v).apply() }

    /** Daily cap in megabytes; 0 = no cap. */
    var dailyCapMb: Int
        get() = prefs.getInt(KEY_CAP_MB, 0)
        set(v) { prefs.edit().putInt(KEY_CAP_MB, v.coerceAtLeast(0)).apply() }

    private fun dayKey(): Long = java.util.Calendar.getInstance().let { it.get(java.util.Calendar.YEAR) * 1000L + it.get(java.util.Calendar.DAY_OF_YEAR) }

    private fun budget(): GatewayModel.DataBudget =
        GatewayModel.DataBudget(dailyCapMb * 1_048_576L, prefs.getLong(KEY_USED, 0L), prefs.getLong(KEY_DAY, -1L))

    fun usedToday(): Long = budget().also { it.canSpend(0, dayKey()) }.used

    fun canSpend(bytes: Long): Boolean = budget().canSpend(bytes, dayKey())

    /** Counts [bytes] relayed for others; false (nothing counted) when the daily cap would be exceeded. */
    @Synchronized fun spend(bytes: Long): Boolean {
        val b = budget()
        val ok = b.spend(bytes, dayKey())
        prefs.edit().putLong(KEY_USED, b.used).putLong(KEY_DAY, b.day).apply()
        return ok
    }

    // ── uplink quality ───────────────────────────────────────────────────────
    @Volatile var rttMs: Int = -1; private set
    val net: NetworkMonitor.State get() = monitor.state
    @Volatile private var probing = false

    /** RTT to the signal server (HTTPS /health), measured off the main thread; -1 when unreachable. */
    fun probeRtt() {
        if (!com.opencall.relay.LaunchFlags.mayStartGateway()) { rttMs = -1; return }
        if (probing || !monitor.state.validated) { if (!monitor.state.validated) rttMs = -1; return }
        probing = true
        Thread({
            try {
                val t0 = System.nanoTime()
                OcpHttp.client.newCall(Request.Builder().url(OcpHttp.SIGNAL_HTTP + "/health").head().build()).execute().use { r ->
                    rttMs = if (r.code < 500) ((System.nanoTime() - t0) / 1_000_000L).toInt() else -1
                }
            } catch (_: Exception) { rttMs = -1 } finally { probing = false }
        }, "UplinkProbe").start()
    }

    companion object {
        private const val KEY_ENABLED = "gateway_share_enabled"
        private const val KEY_ALWAYS = "gateway_always"
        private const val KEY_CAP_MB = "gateway_daily_cap_mb"
        private const val KEY_USED = "gateway_used_bytes"
        private const val KEY_DAY = "gateway_used_day"
        const val PROBE_INTERVAL_MS = 30_000L
        @Volatile private var instance: GatewaySettings? = null
        fun get(context: Context): GatewaySettings =
            instance ?: synchronized(this) { instance ?: GatewaySettings(context.applicationContext).also { instance = it } }
    }
}
