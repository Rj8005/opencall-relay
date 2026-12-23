package com.opencall.relay.online

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A2.3/A5.1: the one place that watches the default network. [State.validated] is NET_CAPABILITY_VALIDATED (the OS
 * has actually reached the internet through it, unlike plain INTERNET); [State.metered], [State.bandwidthConstrained]
 * and [State.satellite] feed gateway scoring and thin-pipe mode (B5/B8).
 */
class NetworkMonitor private constructor(context: Context) {
    data class State(
        val validated: Boolean = false,
        val metered: Boolean = true,
        /** NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED missing (API 34+) or TRANSPORT_SATELLITE present. */
        val bandwidthConstrained: Boolean = false,
        val satellite: Boolean = false
    )

    fun interface Listener { fun onChanged(state: State) }

    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val listeners = CopyOnWriteArrayList<Listener>()
    @Volatile var state: State = State()
        private set
    private var started = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(fromCaps(caps))
        override fun onLost(network: Network) = update(State())
    }

    @Synchronized fun start() {
        if (started) return
        started = true
        try {
            cm.registerDefaultNetworkCallback(callback)
        } catch (_: Exception) {
            // some OEMs throw when the permission was revoked — stay "not validated"
            started = false
        }
    }

    @Synchronized fun stop() {
        if (!started) return
        try { cm.unregisterNetworkCallback(callback) } catch (_: Exception) {}
        started = false
        update(State())
    }

    fun addListener(l: Listener) { listeners.add(l); l.onChanged(state) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    private fun update(s: State) {
        if (s == state) return
        state = s
        listeners.forEach { it.onChanged(s) }
    }

    companion object {
        @Volatile private var instance: NetworkMonitor? = null
        fun get(context: Context): NetworkMonitor =
            instance ?: synchronized(this) { instance ?: NetworkMonitor(context.applicationContext).also { instance = it } }

        // TRANSPORT_SATELLITE = 10 (API 35) and NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED = 37 (API 34): constants
        // inlined so this compiles regardless of the SDK the constants were added in.
        private const val TRANSPORT_SATELLITE = 10
        private const val CAP_NOT_BANDWIDTH_CONSTRAINED = 37

        fun fromCaps(caps: NetworkCapabilities): State = stateFor(
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            hasValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            sdkInt = Build.VERSION.SDK_INT,
            satelliteTransport = Build.VERSION.SDK_INT >= 31 && try { caps.hasTransport(TRANSPORT_SATELLITE) } catch (_: Exception) { false },
            notBandwidthConstrained = caps.hasCapability(CAP_NOT_BANDWIDTH_CONSTRAINED)
        )

        /** Pure (no Android types) — the whole capabilities -> state mapping, unit-tested:
         *  - validated  = INTERNET and VALIDATED (the network has actually reached the internet)
         *  - metered    = NOT_METERED is missing
         *  - satellite  = the satellite transport is present (only trusted from API 31 up, where it can be queried)
         *  - constrained = satellite, or (API 34+) NOT_BANDWIDTH_CONSTRAINED is missing — below API 34 the capability does not
         *    exist, so its absence says nothing and must not make every network look constrained. */
        fun stateFor(hasInternet: Boolean, hasValidated: Boolean, notMetered: Boolean, sdkInt: Int,
                     satelliteTransport: Boolean, notBandwidthConstrained: Boolean): State {
            val satellite = sdkInt >= 31 && satelliteTransport
            val constrained = satellite || (sdkInt >= 34 && !notBandwidthConstrained)
            return State(hasInternet && hasValidated, !notMetered, constrained, satellite)
        }
    }
}
