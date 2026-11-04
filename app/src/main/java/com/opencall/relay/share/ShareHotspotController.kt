package com.opencall.relay.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface

/** Everything the service needs once the hotspot is up. */
data class HotspotInfo(
    val ssid: String,
    val passphrase: String,
    /** "WPA" or "SAE". */
    val securityType: String,
    val address: Inet4Address
)

/**
 * Share OpenCall: owns exactly one LocalOnlyHotspot reservation. API 30+ only
 * — below that [start] reports a failure without touching the hotspot API.
 * Credentials always come from the system (read back from the reservation's
 * SoftApConfiguration); no custom SSID or passphrase is ever attempted.
 */
class ShareHotspotController(
    context: Context,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun onHotspotReady(info: HotspotInfo)
        fun onHotspotFailed(reason: String)
        /** The system (or the user, from Settings) turned the hotspot off. */
        fun onHotspotStopped()
    }

    companion object {
        private const val IP_POLL_INTERVAL_MS = 250L
        private const val IP_POLL_BUDGET_MS = 3_000L

        /** Interface-name prefixes that are never the hotspot (mobile data, tunnels, Wi-Fi Direct, loopback). */
        private val NON_HOTSPOT_PREFIXES = listOf(
            "lo", "rmnet", "ccmni", "v4-", "clat", "dummy", "tun", "ppp", "ipsec", "p2p", "bt-pan", "rev_"
        )
        /** Preferred when several candidates remain: ap*, softap*, swlan*, wlan1*, wlan2*. */
        private val PREFERRED_PREFIXES = listOf("ap", "softap", "swlan", "wlan1", "wlan2")
        private const val IFACE_LOG_INTERVAL_MS = 1_000L

        fun failureReason(code: Int): String = when (code) {
            WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
                "No Wi-Fi channel is free right now."
            WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC ->
                "The hotspot couldn't start."
            WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
                "Wi-Fi is busy with another mode (hotspot, tethering or Wi-Fi Direct). Turn it off and try again."
            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
                "Hotspot is blocked on this phone (device policy or carrier)."
            else -> "The hotspot couldn't start (code $code)."
        }
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var startPending = false
    private var stopped = false
    private var pollRunnable: Runnable? = null

    /** Main thread. Ignored while a start is pending or a reservation is held (one reservation only). */
    fun start() {
        Log.d(
            "OFFTRACE",
            "SHARE: iface rules exclude=[loopback, down, any iface of a connected network, prefixes ${NON_HOTSPOT_PREFIXES.joinToString(",") { "$it*" }}] " +
                "require=[site-local IPv4, not wildcard] prefer=[${PREFERRED_PREFIXES.joinToString(",") { "$it*" }}]"
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.d("OFFTRACE", "SHARE: hotspot unsupported sdk=${Build.VERSION.SDK_INT}")
            callbacks.onHotspotFailed("Sharing over Wi-Fi needs Android 11 or newer.")
            return
        }
        if (startPending || reservation != null) return
        startPending = true
        stopped = false
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            startPending = false
            callbacks.onHotspotFailed("Wi-Fi isn't available on this phone.")
            return
        }
        try {
            Log.d("OFFTRACE", "SHARE: hotspot starting")
            wm.startLocalOnlyHotspot(hotspotCallback, main)
        } catch (e: SecurityException) {
            startPending = false
            Log.w("OFFTRACE", "SHARE: hotspot start denied ${e.javaClass.simpleName}:${e.message}")
            callbacks.onHotspotFailed("Permission needed: allow Nearby devices (or Location) and turn Location on.")
        } catch (e: Exception) {
            startPending = false
            Log.w("OFFTRACE", "SHARE: hotspot start threw ${e.javaClass.simpleName}:${e.message}")
            callbacks.onHotspotFailed("The hotspot couldn't start.")
        }
    }

    /** Idempotent. Always closes the reservation. */
    fun stop() {
        stopped = true
        startPending = false
        pollRunnable?.let { main.removeCallbacks(it) }
        pollRunnable = null
        closeReservation()
    }

    private fun closeReservation() {
        val r = reservation
        reservation = null
        if (r != null) {
            try { r.close() } catch (e: Exception) {
                Log.w("OFFTRACE", "SHARE: reservation close failed ${e.javaClass.simpleName}")
            }
            Log.d("OFFTRACE", "SHARE: hotspot reservation closed")
        }
    }

    private val hotspotCallback = object : WifiManager.LocalOnlyHotspotCallback() {
        override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
            startPending = false
            if (stopped) {
                // stop() ran while the system was still starting the hotspot.
                try { res.close() } catch (_: Exception) {}
                return
            }
            reservation = res
            handleStarted(res)
        }

        override fun onStopped() {
            val hadReservation = reservation != null
            reservation = null
            Log.d("OFFTRACE", "SHARE: hotspot stopped by system hadReservation=$hadReservation")
            if (!stopped) callbacks.onHotspotStopped()
        }

        override fun onFailed(reason: Int) {
            startPending = false
            Log.w("OFFTRACE", "SHARE: hotspot failed reason=$reason")
            if (!stopped) callbacks.onHotspotFailed(failureReason(reason))
        }
    }

    private fun handleStarted(res: WifiManager.LocalOnlyHotspotReservation) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val cfg: SoftApConfiguration? = res.softApConfiguration
        if (cfg == null) {
            abortWith("The hotspot didn't report its settings.")
            return
        }
        val ssid = readSsid(cfg)
        val pass = cfg.passphrase
        val security = when (cfg.securityType) {
            SoftApConfiguration.SECURITY_TYPE_WPA2_PSK,
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION -> "WPA"
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> "SAE"
            else -> null
        }
        if (ssid.isNullOrBlank() || pass.isNullOrEmpty() || security == null) {
            Log.w("OFFTRACE", "SHARE: hotspot credentials unusable ssidOk=${!ssid.isNullOrBlank()} passOk=${!pass.isNullOrEmpty()} security=${cfg.securityType}")
            abortWith("The hotspot isn't password protected, so it can't be shared safely.")
            return
        }
        Log.d("OFFTRACE", "SHARE: hotspot up security=$security band=${cfg.band}")
        pollForAddress(ssid, pass, security, SystemClock.elapsedRealtime())
    }

    private fun readSsid(cfg: SoftApConfiguration): String? {
        @Suppress("DEPRECATION")
        val direct = cfg.ssid?.let { stripQuotes(it) }
        if (!direct.isNullOrBlank()) return direct
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val bytes = cfg.wifiSsid?.bytes
            if (bytes != null && bytes.isNotEmpty()) return stripQuotes(String(bytes, Charsets.UTF_8))
        }
        return null
    }

    private fun stripQuotes(s: String): String =
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) s.substring(1, s.length - 1) else s

    private fun pollForAddress(ssid: String, pass: String, security: String, startedAtMs: Long) {
        if (stopped) return
        val address = findHotspotAddress()
        if (address != null) {
            pollRunnable = null
            Log.d("OFFTRACE", "SHARE: hotspot address found")
            callbacks.onHotspotReady(HotspotInfo(ssid, pass, security, address))
            return
        }
        if (SystemClock.elapsedRealtime() - startedAtMs >= IP_POLL_BUDGET_MS) {
            pollRunnable = null
            abortWith("Couldn't find the hotspot's network address.")
            return
        }
        val r = Runnable { pollForAddress(ssid, pass, security, startedAtMs) }
        pollRunnable = r
        main.postDelayed(r, IP_POLL_INTERVAL_MS)
    }

    private fun abortWith(reason: String) {
        closeReservation()
        if (!stopped) callbacks.onHotspotFailed(reason)
    }

    /**
     * A site-local IPv4 on an up, non-loopback interface that does NOT belong
     * to any connected network the OS knows about (the STA Wi-Fi and mobile
     * data interfaces show up there; a local-only hotspot's does not). Never
     * returns a wildcard address.
     */
    @Suppress("DEPRECATION")
    private fun findHotspotAddress(): Inet4Address? {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val networkIfaces = HashSet<String>()
        try {
            cm?.activeNetwork?.let { n -> cm.getLinkProperties(n)?.interfaceName?.let { networkIfaces.add(it) } }
            cm?.allNetworks?.forEach { n -> cm.getLinkProperties(n)?.interfaceName?.let { networkIfaces.add(it) } }
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: link properties read failed ${e.javaClass.simpleName}")
        }
        val candidates = ArrayList<Pair<String, Inet4Address>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (ni in ifaces) {
                val name = ni.name ?: continue
                val up = ni.isUp
                val loopback = ni.isLoopback
                val siteLocal = ni.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress && !it.isAnyLocalAddress }
                val prefixHit = NON_HOTSPOT_PREFIXES.firstOrNull { name.startsWith(it) }
                val reason: String? = when {
                    loopback || name == "lo" -> "loopback"
                    !up -> "down"
                    name in networkIfaces -> "owned-by-connected-network"
                    prefixHit != null -> "excluded-prefix:$prefixHit*"
                    siteLocal.isEmpty() -> "no-site-local-ipv4"
                    else -> null
                }
                logIface(name, up, loopback, siteLocal.firstOrNull(), reason)
                if (reason == null) siteLocal.forEach { candidates.add(name to it) }
            }
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: interface scan failed ${e.javaClass.simpleName}")
            return null
        }
        val preferred = candidates.firstOrNull { (name, _) -> PREFERRED_PREFIXES.any { name.startsWith(it) } }
        val chosen = preferred ?: candidates.firstOrNull() ?: return null
        Log.d(
            "OFFTRACE",
            "SHARE: hotspot iface chosen=${chosen.first} preferred=${preferred != null} " +
                "candidates=${candidates.joinToString(",") { it.first }} excludedNetworks=${networkIfaces.size}"
        )
        return chosen.second
    }

    private val ifaceLastLoggedAtMs = HashMap<String, Long>()

    /** One line per interface, at most once per second each (the address poll runs every 250 ms). */
    private fun logIface(name: String, up: Boolean, loopback: Boolean, siteLocal: Inet4Address?, excludedReason: String?) {
        val now = SystemClock.elapsedRealtime()
        if (now - (ifaceLastLoggedAtMs[name] ?: 0L) < IFACE_LOG_INTERVAL_MS) return
        ifaceLastLoggedAtMs[name] = now
        val masked = siteLocal?.address?.let { "${it[0].toInt() and 0xFF}.${it[1].toInt() and 0xFF}.x.x" } ?: "none"
        Log.d(
            "OFFTRACE",
            "SHARE: iface name=$name up=$up loopback=$loopback siteLocalV4=$masked " +
                (if (excludedReason != null) "excluded=$excludedReason" else "candidate")
        )
    }
}
